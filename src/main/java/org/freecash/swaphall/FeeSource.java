package org.freecash.swaphall;

import com.google.gson.JsonArray;
import data.apipData.Fcdsl;
import data.feipData.ServiceHistory;
import data.fchData.Cash;
import data.fchData.OpReturn;
import data.fchData.Tx;
import fapi.FapiCode;
import fapi.client.FapiClient;
import fapi.message.FapiResponse;
import java.io.IOException;
import java.util.*;
import java.util.function.Supplier;

import static org.freecash.swaphall.BchCheck.ELECTRUM;
import static org.freecash.swaphall.Model.*;

/** The fee book's reads from the hall's own sources. Opened for one round or one check, connecting only where it is asked. */
final class FeeSource implements FeeBook.Source {
    private final int queries;
    FeeSource() { this(100); }
    /** {@code queries}: how much each Electrum server may be asked before this is closed. */
    FeeSource(int queries) { this.queries=queries; }
    private ReadSession session;
    private final Map<String,FapiClient> fch=new TreeMap<>();
    private final Map<Network,List<BchElectrum>> others=new EnumMap<>(Network.class);

    FapiClient fch(String host) throws IOException {
        if (session==null) session=new ReadSession();
        var c=fch.get(host);
        if (c==null) fch.put(host,c=session.registry("fudp://"+host+":8500"));
        return c;
    }
    /** FCH transactions in blocks only: a server's list of unconfirmed ones is another call. */
    private Tx fchTx(String txid) throws Exception {
        Exception last=null;
        for (String host:new TreeSet<>(ReadSession.FAPI.keySet())) {
            try {
                var q=new Fcdsl();
                q.setEntity(constants.IndicesNames.TX);
                q.addNewQuery().addNewTerms().addNewFields(constants.FieldNames.ID).addNewValues(txid);
                q.addSize(2);
                FapiResponse r=fch(host).query("base.search",q);
                if (r==null || r.getCode()==null || r.getCode()!=FapiCode.SUCCESS) throw new IOException("No FCH transaction");
                var found=utils.ObjectUtils.objectToList(r.getData(),Tx.class);
                if (found==null || found.size()!=1 || !txid.equals(found.get(0).getId()) || found.get(0).getRawTx()==null
                        || found.get(0).getHeight()==null || found.get(0).getHeight()<=0) throw new IOException("No FCH transaction bytes");
                return found.get(0);
            } catch (Exception e) { last=e; }
        }
        throw last;
    }
    List<BchElectrum> electrum(Network n) throws IOException {
        var all=others.get(n);
        if (all==null) {
            if (n==Network.DOGE) all=MonitorSources.dogeOperators().stream().map(o->DogeHistory.open(o,queries)).toList();
            else {
                var e=BchElectrum.fromEnvironment(queries);
                if (e==null) throw new IOException("No Electrum servers configured");
                all=List.of(e);
            }
            others.put(n,all);
        }
        return all;
    }

    @Override public byte[] tx(Network n,String txid) throws Exception {
        if (n==Network.FCH) return HexFormat.of().parseHex(fchTx(txid).getRawTx());
        Exception last=null;
        for (var e:electrum(n)) {
            try { return DogeHistory.bytes(e,txid); }
            catch (Exception x) { last=x; }
        }
        throw last;
    }
    @Override public boolean mined(Network n,String txid,String address) throws Exception {
        if (n==Network.FCH) return fchTx(txid)!=null;
        String hash=n==Network.DOGE?DogeHistory.scriptHash(address):BchHistory.scriptHash(address);
        Exception last=null;
        for (var e:electrum(n)) {
            try {
                JsonArray rows=e.read(ELECTRUM+"history/"+hash).getAsJsonArray("history");
                for (var row:rows) if (row.getAsJsonObject().get("tx_hash").getAsString().equals(txid))
                    return row.getAsJsonObject().get("height").getAsLong()>0;
                return false;
            } catch (Exception x) { last=x; }
        }
        throw last;
    }
    @Override public List<ServiceHistory> history(String sid) throws Exception {
        List<ServiceHistory> first=null;
        for (String host:new TreeSet<>(ReadSession.FAPI.keySet())) {
            var h=Setup.history(fch(host),sid);
            if (first==null) first=h;
            else require(JSON.toJson(first).equals(JSON.toJson(h)),"The FCH sources disagree on a service's history");
        }
        return first;
    }
    @Override public void close() {
        others.values().forEach(l->l.forEach(BchElectrum::close));
        if (session!=null) try { session.close(); } catch (IOException ignored) { /* only its temporary folder is left */ }
    }

    /**
     * The client the FAPI server looks for top-ups through. A dealer's hall fee arrives at the same address,
     * but it is not the dealer's balance (FBSP2V6, "Not a top-up"): such a payment is shown without its
     * sender, which the scanner passes over. If that can't be told, the answer fails and is asked for again.
     */
    static final class TopUps extends FapiClient {
        private final Supplier<List<Config>> pairs;
        /** References are looked for up to this payment number, in each of the hall's pairs. */
        static final int NUMBERS=10_000;
        TopUps(fudp.node.FudpNode node,FapiClient peer,Supplier<List<Config>> pairs) {
            super(node,peer.getServicePeerId(),peer.getServiceSid(),30,null);
            this.pairs=pairs;
        }
        @Override public FapiResponse query(String api,Fcdsl q) {
            var r=super.query(api,q);
            if (!"base.search".equals(api) || !constants.IndicesNames.CASH.equals(q.getEntity())
                    || r==null || r.getCode()==null || r.getCode()!=FapiCode.SUCCESS) return r;
            var cashes=utils.ObjectUtils.objectToList(r.getData(),Cash.class);
            if (cashes==null) return r;
            r.setData(withoutFees(cashes,pairs.get(),ids->{
                var f=new Fcdsl();
                f.setEntity(constants.IndicesNames.OPRETURN);
                f.addIds(ids);
                var o=super.query("base.getByIds",f);
                if (o!=null && Integer.valueOf(FapiCode.NOT_FOUND).equals(o.getCode())) return Map.of();
                if (o==null || !Integer.valueOf(FapiCode.SUCCESS).equals(o.getCode()))
                    throw new fapi.chain.ChainUnavailableException("The references of the dealers' payments could not be read");
                Map<String,String> out=new HashMap<>();
                var got=utils.ObjectUtils.objectToMap(o.getData(),String.class,OpReturn.class);
                if (got!=null) got.forEach((id,x)->{ if (x!=null && x.getOpReturn()!=null) out.put(id,x.getOpReturn()); });
                return out;
            }));
            return r;
        }
    }
    static List<Cash> withoutFees(List<Cash> cashes,List<Config> pairs,java.util.function.Function<List<String>,Map<String,String>> references) {
        Map<String,Set<String>> sids=new HashMap<>();
        for (Config c:pairs) for (Dealer d:c.dealers()) {
            sids.computeIfAbsent(d.fch().dealer(),k->new HashSet<>()).add(d.sid());
            for (var p:d.fch().previousDealers()) sids.computeIfAbsent(p.dealer(),k->new HashSet<>()).add(d.sid());
        }
        var ids=cashes.stream().filter(c->c!=null && sids.containsKey(c.getIssuer()) && c.getBirthTxId()!=null)
                .map(Cash::getBirthTxId).distinct().toList();
        if (ids.isEmpty()) return cashes;
        Map<String,String> marked=new HashMap<>();
        for (int i=0;i<ids.size();i+=100) marked.putAll(references.apply(ids.subList(i,Math.min(i+100,ids.size()))));
        for (Cash c:cashes) {
            if (c==null || !sids.containsKey(c.getIssuer())) continue;
            String ref=marked.get(c.getBirthTxId());
            if (!hex(ref)) continue;
            boolean fee=false;
            for (String sid:sids.get(c.getIssuer()))
                for (int i=1;i<=TopUps.NUMBERS && !fee;i++) fee=FeeTerms.digest(sid,Network.FCH,pairs.get(0).hallId(),i,"fee").equals(ref);
            if (fee) c.setIssuer(null);
        }
        return cashes;
    }
}
