package org.freecash.swaphall;

import constants.FieldNames;
import constants.IndicesNames;
import data.apipData.Fcdsl;
import data.fchData.Cash;
import data.feipData.Service;
import data.feipData.ServiceHistory;
import fapi.FapiCode;
import fapi.client.FapiClient;
import fapi.message.FapiResponse;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.*;

import static org.freecash.swaphall.BchCheck.ELECTRUM;
import static org.freecash.swaphall.Model.*;

/**
 * The hall's own coins and credit, from its own sources. Chain data is read under a temporary key, so it can
 * be read when the hall's credit is used up; only the credit itself is asked for under the hall key. Both FCH
 * servers, and both DOGE operators, must agree. BCH comes from one server, each transaction checked by its hash.
 */
final class HallMoneySource implements HallMoney.Source {
    private final FeeSource chains=new FeeSource(2000);
    private final String fid;
    private final byte[] key;
    private ReadSession own;
    /** Mined transactions never change: kept between looks. */
    private final Map<String,RawTx> known;
    private final Map<Network,Map<String,Long>> histories=new EnumMap<>(Network.class);

    HallMoneySource(String fid,byte[] key,Map<String,RawTx> known) { this.fid=fid; this.key=key; this.known=known; }

    private static FapiResponse ok(FapiResponse r,String what) throws IOException {
        if (r==null || r.getCode()==null || r.getCode()!=FapiCode.SUCCESS && !FapiSource.countedEmpty(r)) throw new IOException(what);
        return r;
    }
    private static List<Cash> cash(FapiResponse r) {
        var all=utils.ObjectUtils.objectToList(r.getData(),Cash.class);
        return all==null?List.of():all;
    }

    @Override public List<HallMoney.Coin> coins(Network n) throws Exception {
        if (n!=Network.FCH) {
            List<HallMoney.Coin> out=new ArrayList<>();
            Set<String> gone=new HashSet<>();
            var mined=history(n);
            String script=Relay.p2pkh(fid);
            for (String id:mined.keySet()) for (var in:parsed(n,id).inputs()) gone.add(in.id()+":"+in.index());
            for (var e:mined.entrySet()) {
                var tx=parsed(n,e.getKey());
                // A block reward can't be spent for a while, and a coin with a token not at all here.
                if (e.getValue()<=0 || tx.inputs().get(0).index()==0xffffffff) continue;
                for (int i=0;i<tx.outputs().size();i++) {
                    var o=tx.outputs().get(i);
                    if (o.script().equals(script) && o.units()>0 && !gone.contains(e.getKey()+":"+i))
                        out.add(new HallMoney.Coin(e.getKey(),i,o.units(),e.getValue()));
                }
            }
            return out;
        }
        List<HallMoney.Coin> both=null;
        for (String host:new TreeSet<>(ReadSession.FAPI.keySet())) {
            var q=new Fcdsl();
            q.setEntity(IndicesNames.CASH);
            q.addNewQuery().addNewTerms().addNewFields(FieldNames.OWNER).addNewValues(fid);
            q.addNewFilter().addNewTerms().addNewFields("valid").addNewValues("true");
            q.addSort("value",constants.Values.DESC);
            q.addSize(HallMoney.MAX_INPUTS);
            List<HallMoney.Coin> one=new ArrayList<>();
            for (Cash c:cash(ok(chains.fch(host).query("base.search",q),host+" did not list the hall's coins"))) {
                require(fid.equals(c.getOwner()) && hex(c.getBirthTxId()) && c.getBirthIndex()!=null && c.getValue()!=null,host+" listed another coin");
                if (c.getBirthHeight()==null || c.getBirthHeight()<=0 || c.getValue()<=0 || "coinbase".equals(c.getIssuer())) continue;
                if (c.getLockScript()!=null && !c.getLockScript().equalsIgnoreCase(Relay.p2pkh(fid))) continue;
                one.add(new HallMoney.Coin(c.getBirthTxId(),c.getBirthIndex(),c.getValue(),c.getBirthHeight()));
            }
            if (both==null) both=one; else both.retainAll(new HashSet<>(one));
        }
        return both;
    }

    @Override public Map<String,HallMoney.Spent> spent(Network n,List<String> coins) throws Exception {
        Map<String,HallMoney.Spent> out=new HashMap<>();
        if (n!=Network.FCH) {
            for (var e:history(n).entrySet()) if (e.getValue()>0)
                for (var in:parsed(n,e.getKey()).inputs())
                    if (coins.contains(in.id()+":"+in.index())) out.put(in.id()+":"+in.index(),new HallMoney.Spent(e.getKey(),e.getValue()));
            return out;
        }
        String[] ids=coins.stream().map(c->c.substring(0,64)).distinct().toArray(String[]::new);
        boolean first=true;
        for (String host:new TreeSet<>(ReadSession.FAPI.keySet())) {
            Map<String,HallMoney.Spent> one=new HashMap<>();
            var q=new Fcdsl();
            q.setEntity(IndicesNames.CASH);
            q.addNewQuery().addNewTerms().addNewFields("birthTxId").addNewValues(ids);
            q.addNewFilter().addNewTerms().addNewFields(FieldNames.OWNER).addNewValues(fid);
            q.addSize(1000);
            for (Cash c:cash(ok(chains.fch(host).query("base.search",q),host+" did not show the payment's coins"))) {
                String id=c.getBirthTxId()+":"+c.getBirthIndex();
                if (coins.contains(id) && hex(c.getSpendTxId()) && c.getSpendHeight()!=null && c.getSpendHeight()>0)
                    one.put(id,new HallMoney.Spent(c.getSpendTxId(),c.getSpendHeight()));
            }
            if (first) out=one; else require(out.equals(one),"The FCH sources do not show the same yet");
            first=false;
        }
        return out;
    }

    /** Every transaction of the address with its height, 0 or below while it is in no block. */
    private Map<String,Long> history(Network n) throws Exception {
        var h=histories.get(n);
        if (h!=null) return h;
        String address=RegistrationCheck.address(n,fid), hash=n==Network.DOGE?DogeHistory.scriptHash(address):BchHistory.scriptHash(address);
        for (var e:chains.electrum(n)) {
            Map<String,Long> one=new TreeMap<>();
            for (var row:e.read(ELECTRUM+"history/"+hash).getAsJsonArray("history")) {
                String id=row.getAsJsonObject().get("tx_hash").getAsString();
                require(hex(id) && one.put(id,Math.max(0,row.getAsJsonObject().get("height").getAsLong()))==null,"Invalid "+n+" history");
            }
            if (h==null) h=one; else require(h.equals(one),"The "+n+" operators do not show the same yet");
        }
        histories.put(n,h);
        return h;
    }
    private RawTx parsed(Network n,String id) throws Exception {
        var tx=known.get(id);
        if (tx==null) known.put(id,tx=RawTx.parse(tx(n,id),false));
        return tx;
    }

    @Override public byte[] tx(Network n,String txid) throws Exception { return chains.tx(n,txid); }
    @Override public List<ServiceHistory> history(String sid) throws Exception { return chains.history(sid); }
    @Override public String send(Network n,String raw) throws Exception { return Monitor.broadcast(n,raw); }

    @Override public HallMoney.Server server(String host) throws Exception {
        if (own==null) own=new ReadSession(key);
        FapiClient mine=own.registry("fudp://"+host+":8500");
        String sid=ReadSession.FAPI.get(host).sid();
        var r=service(mine,sid);
        boolean refused=r!=null && Integer.valueOf(FapiCode.PAYMENT_REQUIRED).equals(r.getCode());
        Long credit=mine.getLastBalance();
        // What it refuses for lack of credit it still tells anyone: the price is public.
        if (refused) { r=service(chains.fch(host),sid); if (credit==null) credit=0L; }
        ok(r,host+" did not show its service");
        var found=utils.ObjectUtils.objectToMap(r.getData(),String.class,Service.class);
        return server(host,found==null?null:found.get(sid),credit,refused);
    }
    private static FapiResponse service(FapiClient c,String sid) {
        var q=new Fcdsl();
        q.setEntity(IndicesNames.SERVICE);
        q.addIds(List.of(sid));
        return c.query("base.getByIds",q);
    }
    static HallMoney.Server server(String host,Service s,Long credit,boolean refused) throws IOException {
        if (s==null || s.getDealer()==null || !"fch".equalsIgnoreCase(s.getCurrency())) throw new IOException(host+" publishes no FCH payment address");
        try { return new HallMoney.Server(s.getDealer(),new BigDecimal(s.getMinPayment()).movePointRight(8).longValueExact(),credit,refused); }
        catch (RuntimeException e) { throw new IOException(host+" publishes no usable minimum payment"); }
    }

    @Override public void close() {
        chains.close();
        if (own!=null) try { own.close(); } catch (IOException ignored) { /* only its temporary folder is left */ }
    }
}
