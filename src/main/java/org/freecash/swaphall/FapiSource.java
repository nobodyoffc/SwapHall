package org.freecash.swaphall;

import constants.FieldNames;
import constants.IndicesNames;
import constants.Values;
import data.apipData.Fcdsl;
import data.fchData.Block;
import data.fchData.Cash;
import fapi.FapiCode;
import fapi.chain.ChainUnavailableException;
import fapi.chain.UpstreamChainSource;
import fapi.client.FapiClient;
import fapi.message.FapiResponse;
import utils.ObjectUtils;

import java.util.*;
import java.util.function.Supplier;

import static org.freecash.swaphall.Model.*;

/**
 * FCH history over an existing FC-JDK BASE session. Resolve the current client once
 * per scan so reconnects are picked up without mixing sessions in a batch.
 */
public final class FapiSource implements Source {
    private final Supplier<FapiClient> upstream;
    private final int pageSize;
    private final Source corroborator;

    public FapiSource(Supplier<FapiClient> upstream) { this(upstream,500,null); }
    public FapiSource(Supplier<FapiClient> upstream, Source corroborator) {
        this(upstream,500,corroborator);
    }
    FapiSource(Supplier<FapiClient> upstream, int pageSize, Source corroborator) {
        this.upstream = Objects.requireNonNull(upstream);
        this.corroborator = corroborator;
        require(pageSize > 0 && pageSize <= 1000, "Invalid page size");
        this.pageSize = pageSize;
    }

    @Override public Window read(Head after, Set<String> addresses) {
        require(!addresses.isEmpty(), "Empty watch list");
        FapiClient client = upstream.get();
        if (client == null) throw new ChainUnavailableException("No upstream BASE session");
        Block best = new UpstreamChainSource(() -> client,"SwapHall BASE").bestBlock();
        Head tip = head(best);
        require(tip.height() >= after.height(), "Upstream behind checkpoint");
        if (tip.height() == after.height()) {
            if (!after.equals(tip)) throw new Fork();
            return new Window(after,tip,List.of());
        }

        List<Block> headers = blocks(client,after.height(),tip.height());
        require(!headers.isEmpty() && headers.get(0).getHeight() == after.height(), "Anchor missing");
        if (!head(headers.get(0)).equals(after)) throw new Fork();
        Map<Long,Block> byHeight = new LinkedHashMap<>();
        Head prev = after;
        for (Block header : headers.subList(1,headers.size())) {
            Head here = head(header);
            require(here.height() == Math.incrementExact(prev.height()), "Missing header");
            if (!prev.hash().equals(header.getPreId())) throw new Fork();
            byHeight.put(here.height(),header);
            prev = here;
        }
        require(prev.equals(tip), "Tip changed during read");

        // A recharge scanner only needs valid coins. An order can have been spent
        // between scans. Search births and spends independently, without a valid filter.
        Map<Long,Map<Integer,Tx>> moves = new HashMap<>();
        boolean ambiguous = false;
        for (boolean spend : new boolean[]{false,true}) {
            String field = spend ? FieldNames.SPEND_HEIGHT : FieldNames.BIRTH_HEIGHT;
            List<Cash> rows;
            try {
                rows = search(client,IndicesNames.CASH,field,after.height(),tip.height(),addresses,Cash.class);
            } catch (AmbiguousEmpty e) {
                if (corroborator == null) throw e;
                ambiguous = true;
                continue;
            }
            Set<String> seen = new HashSet<>();
            for (Cash c : rows) {
                require(addresses.contains(c.getOwner()) && c.getId() != null && seen.add(c.getId()),
                        "Duplicate or unrelated cash");
                long height = spend ? c.getSpendHeight() : c.getBirthHeight();
                String block = spend ? c.getSpendBlockId() : c.getBirthBlockId();
                Block header = byHeight.get(height);
                require(header != null && header.getId().equals(block), "Cash has no matching header");
                String txid = spend ? c.getSpendTxId() : c.getBirthTxId();
                int position = spend ? c.getSpendTxIndex() : c.getBirthTxIndex();
                int index = spend ? c.getSpendIndex() : c.getBirthIndex();
                Tx tx = moves.computeIfAbsent(height,h -> new TreeMap<>())
                        .computeIfAbsent(position,p -> new Tx(txid,p));
                require(tx.txid.equals(txid), "Conflicting transaction position");
                (spend ? tx.in : tx.out).add(new Leg(index,c.getOwner(),c.getValue()));
            }
        }
        List<Block> check = blocks(client,tip.height(),tip.height());
        require(check.size() == 1 && head(check.get(0)).equals(tip), "Unstable scan cutoff");

        List<Frame> frames = new ArrayList<>();
        for (Block h : byHeight.values()) {
            List<Movement> transactions = moves.getOrDefault(h.getHeight(),Map.of()).values()
                    .stream().map(Tx::movement).toList();
            frames.add(new Frame(head(h),h.getPreId(),h.getTime(),transactions));
        }
        Window window = new Window(after,tip,frames);
        if (ambiguous) {
            try {
                Window checkWindow = corroborator.read(after,addresses);
                if (!window.equals(checkWindow))
                    throw new ChainUnavailableException("Inconsistent evidence for empty search");
            } catch (Fork conflict) {
                throw conflict;
            } catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                throw new ChainUnavailableException("Unconfirmed empty search",e);
            }
        }
        return window;
    }

    // Older BASE deployments answer both empty and failed searches with a bare NOT_FOUND.
    private static final class AmbiguousEmpty extends ChainUnavailableException {
        AmbiguousEmpty() { super("Ambiguous NOT_FOUND response"); }
    }

    private static Head head(Block b) { return new Head(b.getHeight(),b.getId()); }
    private record Tx(String txid, int pos, List<Leg> in, List<Leg> out) {
        Tx(String txid, int pos) { this(txid,pos,new ArrayList<>(),new ArrayList<>()); }
        Movement movement() { return new Movement(txid,pos,in,out); }
    }

    List<Block> blocks(FapiClient client, long start, long end) {
        return search(client,IndicesNames.BLOCK,FieldNames.HEIGHT,start-1,end,Set.of(),Block.class);
    }

    <T> List<T> search(FapiClient client, String entity, String field, long afterHeight,
                                long through, Set<String> owners, Class<T> type) {
        List<T> result = new ArrayList<>();
        Set<List<String>> cursors = new HashSet<>();
        List<String> after = null;
        Long total = null;
        while (true) {
            Fcdsl q = new Fcdsl();
            q.setEntity(entity);
            q.addNewQuery().addNewRange().addNewFields(field)
                    .addGt(Long.toString(afterHeight)).addLte(Long.toString(through));
            if (!owners.isEmpty()) q.getQuery().addNewTerms().addNewFields(FieldNames.OWNER)
                    .addNewValues(owners.toArray(String[]::new));
            q.addSort(field,Values.ASC);
            q.addSort(FieldNames.ID,Values.ASC);
            q.addSize(pageSize);
            if (after != null) q.setAfter(after);
            FapiResponse r = client.query("base.search",q);
            if (r == null || r.getCode() == null) throw new ChainUnavailableException("Missing BASE response");
            if (r.getCode() == FapiCode.NOT_FOUND && after == null && entity.equals(IndicesNames.CASH)) {
                if (countedEmpty(r)) return List.of();
                require(r.getGot() == null && r.getTotal() == null && r.getData() == null && r.getLast() == null,
                        "Contradictory NOT_FOUND evidence");
                throw new AmbiguousEmpty();
            }
            if (r.getCode() != FapiCode.SUCCESS) throw new ChainUnavailableException("BASE query failed");
            List<T> page = ObjectUtils.objectToList(r.getData(),type);
            require(page != null && page.size() <= pageSize && r.getTotal() != null,
                    "Incomplete BASE result");
            if (total == null) total = r.getTotal();
            require(total.equals(r.getTotal()) && total >= 0 && total < 10_000,
                    "Unstable or capped result count");
            require(r.getGot() == null || r.getGot() == page.size(), "BASE page count mismatch");
            result.addAll(page);
            if (result.size() == total) return result;
            require(!page.isEmpty() && result.size() < total && r.getLast() != null && !r.getLast().isEmpty(),
                    "Incomplete BASE page");
            after = List.copyOf(r.getLast());
            require(cursors.add(after), "Repeated BASE cursor");
        }
    }

    static boolean countedEmpty(FapiResponse r) {
        return r != null && Integer.valueOf(FapiCode.NOT_FOUND).equals(r.getCode())
                && Long.valueOf(0).equals(r.getGot()) && Long.valueOf(0).equals(r.getTotal())
                && r.getData() == null && r.getLast() == null;
    }
}
