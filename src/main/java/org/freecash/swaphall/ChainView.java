package org.freecash.swaphall;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.util.*;

import static org.freecash.swaphall.Model.*;
import static org.freecash.swaphall.AuditArchive.*;
import static org.freecash.swaphall.EvidenceAudit.*;
import static org.freecash.swaphall.SignedSpend.*;

/**
 * After a lost dealer phone's final sweep: the old dealer key's credits and spends, as MySwap's
 * rebuild verifier reads them (integration/reconcile/rebuild.py). Read-only: no wallet, signing or
 * relay.
 *
 * <p>The middle path the owner chose on 2026-12-23. The dealer address's history comes from two
 * independent sources per chain; each transaction is proven against its block header by its Merkle
 * branch, and both sources must list the same transactions at the same blocks and positions. Around
 * the sweep, a complete block range from two pinned captures must also be supplied: inside it,
 * every dealer transaction must be in both histories and every history entry must be in the range,
 * so a transaction both sources left out cannot hide there.
 *
 * <p>The vault balances and the fees payable come from the owner's settings: this view does not
 * scan the vault, and the rebuild verifier bounds the fees by what the settled payouts earned.
 */
final class ChainView {
    record Settings(String sid, String dealerKey, Range fch, Range bch, Map<String,String> sweep,
                    Map<String,Long> vault, Map<String,Long> fees, Integer swapBps, Integer hallBps,
                    Map<String,Long> start) {
        /** {@code start}: the service's published start heights, or null without one. */
        Settings {
            need(hex(sid) && dealerKey != null && dealerKey.matches("0[23][0-9a-f]{64}") && sweep != null
                    && vault != null && fees != null && swapBps != null && hallBps != null,
                    "Missing chain view settings");
            need(start == null || start.keySet().equals(Set.of("FCH", "BCH")) && start.values().stream().noneMatch(Objects::isNull), "A start needs both chains");
        }
    }

    static final Map<Network,Integer> DEPTH = Map.of(Network.FCH, 30, Network.BCH, 10);

    /** One transaction of the dealer address's history, with the header and branch that include it. */
    record Proof(String txid, long height, int position, String header, List<String> branch) {}
    /** One source's history of the dealer address on one chain, and the raw transactions it supplied. */
    record History(String source, List<Proof> proofs, Map<String,String> raw) {}
    record Histories(History fchA, History fchB, History bchA, History bchB) {}

    /**
     * Joins two sources' histories into one chain view ending at the complete range's pinned tip,
     * after checking every Merkle branch, the agreement of both sources and the range around the sweep.
     */
    static Chain history(Network n, History a, History b, Chain range, String dealerKey) {
        need(a != null && b != null && a.proofs() != null && b.proofs() != null && a.raw() != null && b.raw() != null,
                "Missing " + n + " history");
        need(a.source() != null && b.source() != null && !a.source().isBlank()
                && !a.source().trim().equalsIgnoreCase(b.source().trim()), "Two different sources required");
        List<At> one = proven(n, a), two = proven(n, b);
        check(new HashSet<>(one).equals(new HashSet<>(two)) && one.size() == two.size(), n + " history sources disagree");
        Map<String,String> raw = new HashMap<>();
        for (History h : List.of(a, b))
            for (var e : h.raw().entrySet()) {
                String prior = raw.putIfAbsent(e.getKey(), e.getValue().toLowerCase(Locale.ROOT));
                check(prior == null || prior.equalsIgnoreCase(e.getValue()), "Provider transaction bytes differ");
            }
        Head tip = range.tip();
        for (At at : one) check(at.height() <= tip.height(), n + " history beyond the pinned tip");
        // Inside the complete range both views must hold exactly the same dealer transactions.
        long first = range.positions().isEmpty() ? tip.height() + 1 : range.positions().get(0).height();
        Set<String> inRange = new HashSet<>(), inHistory = new HashSet<>();
        for (At at : range.positions()) {
            if (at.position() == 0) continue;
            var tx = SignedSpend.decode(at.id(), range.raw().get(at.id()));
            if (touches(tx, dealerKey)) inRange.add(at.height() + ":" + at.position() + ":" + at.id() + ":" + at.hash());
        }
        for (At at : one) if (at.height() >= first) inHistory.add(at.height() + ":" + at.position() + ":" + at.id() + ":" + at.hash());
        check(inRange.equals(inHistory), n + " history and the complete range around the sweep differ");
        List<At> sorted = new ArrayList<>(one);
        sorted.sort(Comparator.comparingLong(At::height).thenComparingInt(At::position));
        Map<String,String> all = new HashMap<>(range.raw());
        all.putAll(raw);
        return new Chain(n, tip, List.copyOf(sorted), Map.copyOf(all));
    }

    private static List<At> proven(Network n, History h) {
        List<At> out = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (Proof p : h.proofs()) {
            need(p != null && hex(p.txid()) && p.height() > 0 && p.position() > 0 && p.branch() != null,
                    "Invalid history entry");
            check(ids.add(p.txid()), "Repeated history entry");
            var header = BlockProof.rawHeader(p.header());
            check(BlockProof.branch(p.txid(), p.position(), p.branch()).equals(header.root()),
                    "Merkle branch does not reach the block header");
            out.add(new At(n, p.height(), header.hash(), header.time(), p.position(), p.txid()));
        }
        return out;
    }

    private static boolean touches(shade.bitcoinj159.core.Transaction tx, String dealerKey) {
        byte[] key = HexFormat.of().parseHex(dealerKey);
        for (var in : tx.getInputs()) if (signedBy(in.getScriptBytes(), key)) return true;
        String script = SignedSpend.script(dealerKey);
        for (Output o : SignedSpend.outputs(tx)) if (o.script().equals(script)) return true;
        return false;
    }

    static JsonObject build(Settings s, Chain fch, Chain bch) {
        JsonObject view = new JsonObject();
        view.addProperty("dealerSid", s.sid());
        JsonObject depth = new JsonObject(), vault = new JsonObject(), sweep = new JsonObject();
        for (Network n : List.of(Network.FCH, Network.BCH)) {
            depth.addProperty(n.name(), DEPTH.get(n));
            Long v = s.vault().get(n.name());
            String sw = s.sweep().get(n.name());
            need(v != null && v >= 0 && hex(sw), "Missing vault or sweep for " + n);
            vault.addProperty(n.name(), v);
            sweep.addProperty(n.name(), sw);
        }
        view.add("depth", depth);
        view.add("vault", vault);
        view.add("sweep", sweep);
        JsonArray credits = new JsonArray(), transfers = new JsonArray();
        for (Chain chain : List.of(fch, bch)) collect(s, chain, credits, transfers);
        view.add("credits", credits);
        view.add("transfers", transfers);
        JsonObject fees = new JsonObject();
        for (String k : List.of("fchOwner", "fchHall", "bchOwner", "bchHall")) {
            Long v = s.fees().get(k);
            need(v != null && v >= 0, "Missing fees payable");
            fees.addProperty(k, v);
        }
        view.add("fees", fees);
        return view;
    }

    private static void collect(Settings s, Chain chain, JsonArray credits, JsonArray transfers) {
        String script = SignedSpend.script(s.dealerKey());
        byte[] key = HexFormat.of().parseHex(s.dealerKey());
        for (At at : chain.positions()) {
            // Up to the start nothing is this service's order or settlement.
            if (s.start() != null && at.height() <= s.start().get(chain.network().name())) continue;
            if (at.position() == 0) continue;   // the block reward pays no dealer and spends no coin
            var tx = SignedSpend.decode(at.id(), chain.raw().get(at.id()));
            boolean spends = false;
            for (var in : tx.getInputs()) spends |= signedBy(in.getScriptBytes(), key);
            if (spends) {
                Spend spend = SignedSpend.verify(tx, chain.raw());
                JsonObject t = new JsonObject();
                t.addProperty("txid", at.id());
                t.addProperty("asset", chain.network().name());
                t.addProperty("confirmations", chain.depth(at));
                JsonArray inputs = new JsonArray();
                for (var in : tx.getInputs())
                    inputs.add(in.getOutpoint().getHash() + ":" + in.getOutpoint().getIndex());
                t.add("inputs", inputs);
                JsonArray outputs = new JsonArray();
                for (Output o : spend.outputs()) {
                    JsonObject out = new JsonObject();
                    out.addProperty("amount", o.amount());
                    out.addProperty("script", o.script());
                    outputs.add(out);
                }
                t.add("outputs", outputs);
                transfers.add(t);
                continue;
            }
            List<Output> outputs = SignedSpend.outputs(tx);
            for (int i = 0; i < outputs.size(); i++) {
                if (!outputs.get(i).script().equals(script) || outputs.get(i).amount() <= 0) continue;
                JsonObject c = new JsonObject();
                c.addProperty("credit", chain.network() + "|" + at.id() + "|" + i);
                c.addProperty("amount", outputs.get(i).amount());
                c.addProperty("confirmations", chain.depth(at));
                c.addProperty("swapBps", s.swapBps());
                c.addProperty("hallBps", s.hallBps());
                credits.add(c);
            }
        }
    }

    /** An input whose unlocking script ends with a push of this compressed public key. */
    private static boolean signedBy(byte[] unlock, byte[] key) {
        int n = unlock.length;
        if (n < 34 || unlock[n - 34] != 33) return false;
        return Arrays.equals(Arrays.copyOfRange(unlock, n - 33, n), key);
    }

    /** --chain-view SETTINGS HISTORIES RANGE_A RANGE_B */
    static void run(String[] args) throws Exception {
        Settings s = read(Path.of(args[1]), Settings.class);
        Histories h = read(Path.of(args[2]), Histories.class);
        Capture a = read(Path.of(args[3]), Capture.class), b = read(Path.of(args[4]), Capture.class);
        Chain fchRange = compare(Network.FCH, s.fch(), a.fch(), b.fch());
        Chain bchRange = compare(Network.BCH, s.bch(), a.bch(), b.bch());
        JsonObject view = build(s, history(Network.FCH, h.fchA(), h.fchB(), fchRange, s.dealerKey()),
                history(Network.BCH, h.bchA(), h.bchB(), bchRange, s.dealerKey()));
        System.out.println(new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(view));
    }
}
