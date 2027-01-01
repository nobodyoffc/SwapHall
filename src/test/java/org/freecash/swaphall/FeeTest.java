package org.freecash.swaphall;

import com.google.gson.*;
import core.crypto.KeyTools;
import data.fchData.Cash;
import data.feipData.ServiceHistory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import shade.bitcoinj159.core.*;
import shade.bitcoinj159.params.MainNetParams;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;

import static org.freecash.swaphall.DogePairTest.Coin;
import static org.freecash.swaphall.DogePairTest.*;
import static org.freecash.swaphall.Model.*;
import static org.junit.jupiter.api.Assertions.*;

/** What dealers owe the hall, how they pay it, and what an unpaid fee never does (FBSP2V6, "Hall fees"). */
class FeeTest {
    @TempDir Path dir;
    static final HexFormat HEX=HexFormat.of();
    static String pub(int k) { return HEX.formatHex(ECKey.fromPrivate(BigInteger.valueOf(k)).getPubKey()); }
    static final String DEALER=pub(11), VAULT=pub(12), RECOVERY=pub(13), OWNER_KEY=pub(5), HALL_KEY=pub(6), NEW_HALL_KEY=pub(7);
    static final String SID=digest("fee dealer"), HALL=digest("fee hall");
    static final long T=1_800_000_000L, FCH=100_000_000L, FIRST_SWAP=10_000*FCH;

    static Map<String,Object> limits(Network n) {
        return switch (n) {
            case FCH -> Map.of("confirmations","2","feeRate","1","minOutput","546","exposureBps","2000");
            case BCH -> Map.of("confirmations","3","feeRate","1","minOutput","546","exposureBps","2000");
            case DOGE -> Map.of("confirmations","6","feeRate","2000","minOutput","1000000","exposureBps","2000");
        };
    }
    static Side side(Network n) {
        java.util.function.Function<String,String> a=k->RegistrationCheck.address(n,fid(k));
        var l=limits(n);
        return new Side(a.apply(DEALER),a.apply(VAULT),a.apply(RECOVERY),1_000_000*FCH,0,0,Integer.parseInt((String)l.get("confirmations")),
                Long.parseLong((String)l.get("feeRate")),Long.parseLong((String)l.get("minOutput")),2000);
    }

    /** Two chains, the published services, the hall's ledger and its fee book. */
    final class World implements AutoCloseable {
        final Network quote;
        final Map<Network,Head> tip=new EnumMap<>(Network.class);
        final Map<Network,Long> time=new EnumMap<>(Network.class);
        final Map<Network,List<Frame>> waiting=new EnumMap<>(Network.class);
        final Map<String,String> raws=new HashMap<>();
        final Map<String,List<ServiceHistory>> services=new HashMap<>();
        final Map<Network,String> opening=new EnumMap<>(Network.class);
        final List<String> sent=new ArrayList<>();
        final Config config;
        Ledger ledger; FeeBook book; HallHttp http; SwapComponent calls;
        boolean down, historiesDown, unmined;
        java.util.concurrent.Callable<Void> during;
        long now=T+1000;
        World(Network quote) throws Exception {
            this.quote=quote;
            for (Network n:List.of(Network.FCH,quote)) {
                tip.put(n,new Head(5000,digest("start"+n)));
                time.put(n,T);
                waiting.put(n,new ArrayList<>());
                String raw=DogePairTest.pay(1,new Coin(digest("before"+n),0),new Out(1_000_000*FCH,lock(DEALER)));
                raws.put(id(raw),raw);
                opening.put(n,id(raw));
            }
            Side q=side(quote);
            config=new Config(HALL,List.of(fid(OWNER_KEY)),Tips.of(tip.get(Network.FCH),quote,tip.get(quote)),List.of(new Dealer(SID,fid(OWNER_KEY),HALL,
                    digest("terms"),20,5,side(Network.FCH),quote==Network.BCH?q:null,quote==Network.DOGE?q:null)));
            services.put(SID,new ArrayList<>(List.of(dealer("publish",100,Setup.DEALER_V6_DID,HALL,Map.of()))));
            services.put(HALL,new ArrayList<>(List.of(hall("publish",100,HALL_KEY,minimums("1000000000")))));
            open();
        }
        Map<String,String> minimums(String fch) { return Map.of("FCH",fch,quote.name(),"50000000"); }
        void open() throws Exception {
            ledger=new Ledger(dir.resolve("db"),config,true);
            book=new FeeBook(dir.resolve("fees.db"),ledger,()->new FeeBook.Source() {
                @Override public byte[] tx(Network n,String id) throws Exception {
                    if (down || !raws.containsKey(id)) throw new java.io.IOException("down");
                    return HEX.parseHex(raws.get(id));
                }
                @Override public List<ServiceHistory> history(String sid) throws Exception {
                    if (during!=null) during.call();
                    if (historiesDown) throw new IllegalArgumentException("The FCH sources disagree on a service's history");
                    return JSON.fromJson(JSON.toJson(services.get(sid)),new com.google.gson.reflect.TypeToken<List<ServiceHistory>>(){}.getType());
                }
                @Override public boolean mined(Network n,String id,String address) { return !unmined; }
            },150);
            var health=new Monitor.Health("WATCH",false,true,true,"CURRENT",null,null,Map.of());
            http=new HallHttp(ledger,0,Map.of(),Clock.systemUTC(),()->health);
            http.withFees(book);
            http.enableRelay((n,raw)->{ sent.add(raw); return id(raw); },dir.resolve("relays.jsonl"));
            calls=new SwapComponent(config,http,http::deliverFrom,()->true);
        }
        ServiceHistory revision(String op,long height,String signer,Map<String,Object> params) {
            var r=new ServiceHistory();
            r.setOp(op); r.setHeight(height); r.setIndex(1); r.setSigner(signer);
            r.setTime(height<=5000?T-(5000-height)*60:T+(height-5000)*60);
            r.setParams(params);
            return r;
        }
        ServiceHistory dealer(String op,long height,String did,String hall,Map<String,Object> more) {
            var p=new HashMap<String,Object>(Map.of("protocolDids",List.of(Setup.DEALER_DID,did),"swapHallId",hall,"swapFee","20","hallFee","5",
                    "limits",Map.of("FCH",limits(Network.FCH),quote.name(),limits(quote))));
            p.putAll(more);
            return revision(op,height,fid(OWNER_KEY),p);
        }
        ServiceHistory hall(String op,long height,String key,Map<String,String> minimums) {
            var r=revision(op,height,"hall owner",Map.of("protocolDids",List.of(Setup.HALL_V6_DID),"feeMinimums",minimums));
            r.setDealerPubkey(key); r.setDealer(fid(key));
            return r;
        }
        /** One block on a chain with these transactions. */
        World mine(Network n,String... txs) {
            Head last=tip.get(n), at=new Head(last.height()+1,digest(n+"|"+(last.height()+1)+"|"+String.join(",",txs)));
            long when=time.merge(n,60L,Long::sum);
            List<Movement> moved=new ArrayList<>();
            int pos=1;
            for (String raw:txs) {
                raws.put(id(raw),raw);
                var tx=RawTx.parse(HEX.parseHex(raw),n==Network.BCH);
                List<Leg> in=new ArrayList<>(), out=new ArrayList<>();
                for (int i=0;i<tx.inputs().size();i++) {
                    var c=tx.inputs().get(i);
                    if (!raws.containsKey(c.id())) continue;
                    var o=RawTx.parse(HEX.parseHex(raws.get(c.id())),n==Network.BCH).outputs().get(c.index());
                    if (o.script().equals(lock(DEALER))) in.add(new Leg(i,config.dealer(SID).side(n).dealer(),o.units()));
                }
                for (int i=0;i<tx.outputs().size();i++) for (String k:List.of(DEALER,VAULT,RECOVERY))
                    if (tx.outputs().get(i).script().equals(lock(k))) out.add(new Leg(i,RegistrationCheck.address(n,fid(k)),tx.outputs().get(i).units()));
                moved.add(new Movement(id(raw),pos++,in,out,n==Network.DOGE?RawTx.print(HEX.parseHex(raw)):null));
            }
            waiting.get(n).add(new Frame(at,last.hash(),when,moved));
            tip.put(n,at);
            return this;
        }
        World mine(Network n,int blocks) { for (int i=0;i<blocks;i++) mine(n); return this; }
        /** The hall reads both chains. */
        World scan() throws Exception {
            var start=ledger.status().tips();
            ledger.commit(start,new Window(start.fch(),tip.get(Network.FCH),waiting.get(Network.FCH)),
                    new Window(start.get(quote),tip.get(quote),waiting.get(quote)));
            waiting.values().forEach(List::clear);
            return this;
        }
        World round() throws Exception { scan(); book.update(true,now); return this; }
        /** The hall serves for a while without a new block. */
        World serve(long seconds) throws Exception {
            for (long end=now+seconds;now<end;) { now=Math.min(end,now+120); book.update(true,now); }
            return this;
        }
        /** A customer's payment and its payout, mined and final. Returns the payment. */
        String swap(Network n,long amount,int k) throws Exception {
            String deposit=DogePairTest.pay(k,new Coin(digest("customer"+n+k),0),new Out(amount,lock(DEALER)));
            mine(n,deposit).mine(n,200).scan();
            Event e=ledger.deposits().stream().filter(x->x.txid().equals(id(deposit))).findFirst().orElseThrow();
            mine(other(n),payout(e,k));
            return deposit;
        }
        Network other(Network n) { return n==Network.FCH?quote:Network.FCH; }
        String payout(Event e,int k) {
            Network to=other(e.network());
            String raw=signed(to,List.of(new Coin(opening.get(to),0)),new Out(10*FCH,lock(CUSTOMER)),new Out(900_000*FCH-k*100*FCH,lock(DEALER)),
                    new Out(0,referenceScript(e.marker("pay"))));
            opening.put(to,id(raw));
            raws.put(id(raw),raw);
            opening.replace(to,id(raw));
            // The change is the next payout's coin.
            changes.add(id(raw));
            return raw;
        }
        final Set<String> changes=new HashSet<>();
        String signed(Network n,List<Coin> coins,Out... outs) { return signed(n,11,coins,outs); }
        String signed(Network n,int key,List<Coin> coins,Out... outs) {
            var tx=new Transaction(MainNetParams.get());
            tx.setVersion(1);
            coins=coins.stream().map(c->changes.contains(c.txid()) && c.index()==0?new Coin(c.txid(),1):c).toList();
            for (Coin c:coins) tx.addInput(new TransactionInput(MainNetParams.get(),tx,new byte[0],
                    new TransactionOutPoint(MainNetParams.get(),c.index(),Sha256Hash.wrap(c.txid()))));
            for (Out o:outs) tx.addOutput(new TransactionOutput(MainNetParams.get(),tx,shade.bitcoinj159.core.Coin.valueOf(o.units()),HEX.parseHex(o.script())));
            var k=ECKey.fromPrivate(BigInteger.valueOf(key));
            List<byte[]> unlocks=new ArrayList<>();
            for (int i=0;i<coins.size();i++) {
                var from=RawTx.parse(HEX.parseHex(raws.get(coins.get(i).txid())),n==Network.BCH).outputs().get(coins.get(i).index());
                byte[] script=HEX.parseHex(from.script());
                byte type=(byte)(n==Network.DOGE?1:0x41);
                var hash=n==Network.DOGE?tx.hashForSignature(i,script,type):tx.hashForWitnessSignature(i,script,shade.bitcoinj159.core.Coin.valueOf(from.units()),type);
                byte[] sig=k.sign(hash).encodeToDER(), all=new byte[sig.length+36];
                all[0]=(byte)(sig.length+1);
                System.arraycopy(sig,0,all,1,sig.length);
                all[sig.length+1]=type;
                all[sig.length+2]=33;
                System.arraycopy(k.getPubKey(),0,all,sig.length+3,33);
                unlocks.add(all);
            }
            for (int i=0;i<unlocks.size();i++) tx.getInput(i).setScriptSig(new shade.bitcoinj159.script.Script(unlocks.get(i)));
            return HEX.formatHex(tx.bitcoinSerialize());
        }
        String reference(Network n,String payee,long number,String action) { return referenceScript(FeeTerms.digest(SID,n,payee,number,action)); }
        /** A payment of both fees from one coin, whose change goes back. */
        String fee(Network n,Coin coin,long number,long hall,long owner) {
            long in=units(n,coin), fee=Side.fee(n,rate(n),1,owner>0?3:2);
            List<Out> outs=new ArrayList<>(List.of(new Out(hall,lock(HALL_KEY))));
            if (owner>0) outs.add(new Out(owner-fee,lock(OWNER_KEY)));
            outs.add(new Out(in-hall-Math.max(owner,fee),lock(DEALER)));
            outs.add(new Out(0,reference(n,HALL,number,"fee")));
            return signed(n,List.of(coin),outs.toArray(Out[]::new));
        }
        long units(Network n,Coin c) { return RawTx.parse(HEX.parseHex(raws.get(c.txid())),n==Network.BCH).outputs().get(c.index()).units(); }
        long rate(Network n) { return Long.parseLong((String)limits(n).get("feeRate")); }
        HallHttp.Response deliver(Network n,String order,String action,String raw) throws Exception {
            var j=new JsonObject();
            j.addProperty("network",n.name()); j.addProperty("order",order); j.addProperty("action",action); j.addProperty("rawTx",raw);
            return http.deliverFrom(SID,j.toString().getBytes(StandardCharsets.UTF_8));
        }
        HallHttp.Response pay(Network n,long number,String raw) throws Exception { return deliver(n,SID+"|"+n+"|"+HALL+"|"+number,"fee",raw); }
        FeeBook.Debt debt(Network n) { return debt(n,HALL); }
        FeeBook.Debt debt(Network n,String hall) { return book.snapshot().dealers().get(SID).debts().get(n).get(hall); }
        JsonObject call(String api,Map<String,Object> params) {
            var r=calls.handleRequest(fapi.message.FapiRequest.operation(api,params),"someone");
            assertEquals(200,r.getCode()==0?200:r.getCode(),api+" "+r.getMessage());
            return JSON.toJsonTree(r.getData()).getAsJsonObject();
        }
        int listed(Map<String,Object> params) { return call("swap_hall.dealers",params).getAsJsonArray("dealers").size(); }
        @Override public void close() throws Exception { http.close(); book.close(); ledger.close(); }
    }

    /** Two FCH swaps whose hall fee just reaches the minimum of 10 FCH; the payouts are not final yet. */
    private List<String> twoSwaps(World w) throws Exception {
        return List.of(w.swap(Network.FCH,FIRST_SWAP,1),w.swap(Network.FCH,FIRST_SWAP,2));
    }
    private World due(Network quote) throws Exception {
        var w=new World(quote);
        twoSwaps(w);
        w.mine(quote,20).mine(Network.FCH,1);
        w.now=w.time.get(Network.FCH);
        return w.round();
    }

    @Test void theSharedTestValuesHold() throws Exception {
        var v=JsonParser.parseString(Files.readString(LedgerTest.EXAMPLES.resolve("fee-vectors.json"))).getAsJsonObject();
        int checked=0;
        for (var e:v.getAsJsonArray("references")) {
            var r=e.getAsJsonObject();
            Network n=Network.valueOf(r.get("asset").getAsString());
            String sid=r.get("dealerSid").getAsString();
            long number=r.get("number").getAsLong();
            assertEquals(r.get("fee").getAsString(),FeeTerms.digest(sid,n,r.get("hallSid").getAsString(),number,"fee"));
            assertEquals(r.get("ownerfee").getAsString(),FeeTerms.digest(sid,n,sid,number,"ownerfee"));
            checked++;
        }
        for (var e:v.getAsJsonArray("minimums")) {
            var m=e.getAsJsonObject();
            var l=new FeeTerms.Limits(1,m.get("feeRate").getAsLong(),1);
            assertEquals(m.get("counts").getAsLong(),Math.max(m.get("feeMinimum").getAsLong(),l.floor(Network.valueOf(m.get("asset").getAsString()))));
            checked++;
        }
        for (var e:v.getAsJsonArray("amounts")) {
            var a=e.getAsJsonObject();
            long owner=0, hall=0;
            for (var i:a.getAsJsonArray("inputs")) {
                owner+=FeeBook.share(i.getAsLong(),a.get("swapFee").getAsLong());
                hall+=FeeBook.share(i.getAsLong(),a.get("hallFee").getAsLong());
            }
            assertEquals(a.get("ownerEarned").getAsLong(),owner);
            assertEquals(a.get("hallEarned").getAsLong(),hall);
            checked++;
        }
        assertEquals(12,checked);
        assertEquals(328,Side.fee(Network.FCH,1,1,3));
    }

    @ParameterizedTest @EnumSource(value=Network.class,names={"BCH","DOGE"})
    void aDebtGrowsFallsDueIsOverdueAndIsPaid(Network quote) throws Exception {
        try (var w=new World(quote)) {
            var deposits=twoSwaps(w);
            int depth=w.config.dealer(SID).side(quote).confirmations();
            w.mine(quote,depth-3).round();
            assertEquals(0,w.debt(Network.FCH).payable(),"the first payout lacks one confirmation");
            w.mine(quote,1).round();
            var d=w.debt(Network.FCH);
            assertEquals(1_000_000_000,d.earned());
            assertEquals(500_000_000,d.payable(),"the second payout lacks one confirmation");
            assertEquals("ACCRUING",d.state());
            w.mine(quote,20).mine(Network.FCH,1);
            w.now=w.time.get(Network.FCH);
            w.round();
            d=w.debt(Network.FCH);
            assertEquals(List.of(1_000_000_000L,0L,1L,"DUE"),List.of(d.payable(),d.paid(),d.nextNumber(),d.state()));
            assertNotNull(d.dueTime());
            assertEquals("ACCRUING",w.debt(quote).state());
            // The hall was not serving before this round, so no time has passed yet.
            w.serve(FeeBook.GRACE-3600);
            assertEquals("DUE",w.debt(Network.FCH).state());
            assertEquals(1,w.listed(Map.of()));
            w.serve(2*3600);
            assertEquals("OVERDUE",w.debt(Network.FCH).state());

            // Left out of both lists unless asked for; everything else goes on.
            assertEquals(0,w.listed(Map.of()));
            var all=w.call("swap_hall.dealers",Map.of("all",true)).getAsJsonArray("dealers");
            assertTrue(all.get(0).getAsJsonObject().get("feeOverdue").getAsBoolean());
            assertEquals(0,w.call("swap_hall.pairs",Map.of()).getAsJsonArray("pairs").get(0).getAsJsonObject().getAsJsonArray("dealers").size());
            var pairs=w.call("swap_hall.pairs",Map.of("all",true)).getAsJsonArray("pairs").get(0).getAsJsonObject();
            assertEquals(1,pairs.getAsJsonArray("dealers").size());
            assertEquals(SID,pairs.getAsJsonArray("feeOverdue").get(0).getAsString());
            var fees=w.call("swap_hall.fees",Map.of("sid",SID));
            assertEquals("OVERDUE",fees.getAsJsonObject("assets").getAsJsonObject("FCH").get("state").getAsString());
            assertTrue(w.call("swap_hall.payment",Map.of("network","FCH","txid",id(deposits.get(0)),"pair","FCH/"+quote)).toString().contains(id(deposits.get(0))));

            // A customer who pays an overdue dealer is still served.
            String late=DogePairTest.pay(3,new Coin(digest("late"),0),new Out(FCH,lock(DEALER)));
            w.mine(Network.FCH,late).mine(Network.FCH,5).round();
            Event e=w.ledger.deposits().stream().filter(x->x.txid().equals(id(late))).findFirst().orElseThrow();
            assertEquals(200,w.deliver(quote,e.id(),"pay",w.payout(e,3)).code());

            String raw=w.fee(Network.FCH,new Coin(id(deposits.get(0)),0),1,1_000_000_000,4_000_000_000L);
            w.sent.clear();
            var ok=w.pay(Network.FCH,1,raw);
            assertEquals(200,ok.code(),JSON.toJson(ok.body()));
            assertEquals(200,w.pay(Network.FCH,1,raw).code(),"the same record again");
            assertEquals(List.of(raw,raw),w.sent);
            assertEquals("OVERDUE",w.debt(Network.FCH).state(),"a relay is not a payment");
            w.mine(Network.FCH,raw).round();
            d=w.debt(Network.FCH);
            assertEquals(List.of(0L,1_000_000_000L,2L,"ACCRUING",id(raw)),List.of(d.payable(),d.paid(),d.nextNumber(),d.state(),d.lastPayment()));
            assertEquals(1,w.listed(Map.of()));
            // Mined: the same record gives the same answer, and nothing is sent.
            w.sent.clear();
            assertEquals(200,w.pay(Network.FCH,1,raw).code());
            assertTrue(w.sent.isEmpty());
            var left=w.book.snapshot().dealers().get(SID).left().get(Network.FCH);
            assertEquals(0,left.owner(),"the owner's part bore the network fee");
            // Its own record survives a restart, time served included.
            var before=w.debt(Network.FCH);
            w.close();
            w.open();
            assertNull(w.book.snapshot());
            assertEquals(1,w.listed(Map.of()));
            w.now+=60;
            w.down=true;
            w.historiesDown=true;
            w.book.update(true,w.now);
            assertEquals(before,w.debt(Network.FCH));
        }
    }

    @ParameterizedTest @EnumSource(value=Network.class,names={"BCH","DOGE"})
    void feesOfTheOtherCoinArePaidInItsOwnForm(Network quote) throws Exception {
        try (var w=new World(quote)) {
            String deposit=w.swap(quote,FIRST_SWAP,1);
            w.mine(Network.FCH,40).mine(quote,1);
            w.round();
            assertEquals("DUE",w.debt(quote).state());
            String raw=w.fee(quote,new Coin(id(deposit),0),1,500_000_000,2_000_000_000L);
            var ok=w.pay(quote,1,raw);
            assertEquals(200,ok.code(),JSON.toJson(ok.body()));
            // On DOGE a miner may change its ID: it is still this payment.
            String mined=quote==Network.DOGE?DogePairTest.tx(DEALER,7,1,List.of(new Coin(id(deposit),0)),outs(raw)):raw;
            w.mine(quote,mined).round();
            assertEquals(500_000_000,w.debt(quote).paid());
            w.sent.clear();
            assertEquals(200,w.pay(quote,1,raw).code());
            assertTrue(w.sent.isEmpty());
        }
    }
    static Out[] outs(String raw) {
        return RawTx.parse(HEX.parseHex(raw),false).outputs().stream().map(o->new Out(o.units(),o.script())).toArray(Out[]::new);
    }

    @Test void onlyAPaymentByTheRulesIsRelayed() throws Exception {
        try (var w=due(Network.DOGE)) {
            Network n=Network.FCH;
            var deposits=w.ledger.deposits();
            Coin coin=new Coin(deposits.get(0).txid(),0);
            long in=FIRST_SWAP, h=1_000_000_000, o=4_000_000_000L;
            Out hall=new Out(h,lock(HALL_KEY)), owner=new Out(o-328,lock(OWNER_KEY)), change=new Out(in-h-o,lock(DEALER)), ref=new Out(0,w.reference(n,HALL,1,"fee"));
            record Bad(String why,int code,long number,String raw) {}
            for (Bad b:List.of(
                    new Bad("another order of the outputs",422,1,w.signed(n,List.of(coin),owner,hall,change,ref)),
                    new Bad("change before the owner",422,1,w.signed(n,List.of(coin),hall,change,owner,ref)),
                    new Bad("one more output",422,1,w.signed(n,List.of(coin),hall,new Out(o-362,lock(OWNER_KEY)),new Out(1000,lock(CUSTOMER)),new Out(change.units()-1000,lock(DEALER)),ref)),
                    new Bad("the reference isn't last",422,1,w.signed(n,List.of(coin),hall,owner,ref,change)),
                    new Bad("the hall's fee to a stranger",422,1,w.signed(n,List.of(coin),new Out(h,lock(CUSTOMER)),owner,change,ref)),
                    new Bad("the owner's fee to a stranger",422,1,w.signed(n,List.of(coin),hall,new Out(o-328,lock(CUSTOMER)),change,ref)),
                    new Bad("the owner's fee to the vault",422,1,w.signed(n,List.of(coin),hall,new Out(o-328,lock(VAULT)),change,ref)),
                    new Bad("more than the hall earned",422,1,w.signed(n,List.of(coin),new Out(h+1,lock(HALL_KEY)),owner,new Out(change.units()-1,lock(DEALER)),ref)),
                    new Bad("more than the owner earned",422,1,w.signed(n,List.of(coin),hall,new Out(o-327,lock(OWNER_KEY)),new Out(change.units()-1,lock(DEALER)),ref)),
                    new Bad("a higher network fee",422,1,w.signed(n,List.of(coin),hall,new Out(o-329,lock(OWNER_KEY)),change,ref)),
                    new Bad("below the minimum output",422,1,w.signed(n,List.of(coin),hall,new Out(545,lock(OWNER_KEY)),new Out(in-h-545-328,lock(DEALER)),ref)),
                    new Bad("another number's reference",422,1,w.signed(n,List.of(coin),hall,owner,change,new Out(0,w.reference(n,HALL,2,"fee")))),
                    new Bad("the owner's reference",422,1,w.signed(n,List.of(coin),hall,owner,change,new Out(0,w.reference(n,SID,1,"ownerfee")))),
                    new Bad("signed by another key",422,1,w.signed(n,9,List.of(coin),hall,owner,change,ref)),
                    new Bad("a signature over other bytes",422,1,DogePairTest.tx(DEALER,2,0x41,List.of(coin),hall,owner,change,ref)),
                    new Bad("the next number too early",503,2,w.signed(n,List.of(coin),hall,owner,change,new Out(0,w.reference(n,HALL,2,"fee")))),
                    new Bad("a number far ahead",422,7,w.signed(n,List.of(coin),hall,owner,change,new Out(0,w.reference(n,HALL,7,"fee"))))))
                assertEquals(b.code(),w.pay(n,b.number(),b.raw()).code(),b.why());
            // A customer's coin, a coin that isn't there, and one that isn't in a block yet.
            String foreign=DogePairTest.pay(4,new Coin(digest("x"),0),new Out(in,lock(CUSTOMER)));
            w.raws.put(id(foreign),foreign);
            assertEquals(422,w.pay(n,1,w.signed(n,List.of(new Coin(id(foreign),0)),hall,owner,change,ref)).code());
            String fresh=DogePairTest.pay(5,new Coin(digest("y"),0),new Out(in,lock(DEALER)));
            w.raws.put(id(fresh),fresh);
            String early=w.signed(n,List.of(new Coin(id(fresh),0)),hall,owner,change,ref);
            w.unmined=true;
            assertEquals(503,w.pay(n,1,early).code());
            w.unmined=false;
            w.down=true;
            assertEquals(503,w.pay(n,1,early).code());
            w.down=false;
            // Another dealer's or an unknown hall's payment, and malformed records.
            String good=w.signed(n,List.of(coin),hall,owner,change,ref);
            assertEquals(422,w.deliver(n,digest("another")+"|FCH|"+HALL+"|1","fee",good).code());
            assertEquals(422,w.deliver(n,SID+"|FCH|"+digest("other hall")+"|1","fee",good).code());
            for (String order:List.of(SID+"|DOGE|"+HALL+"|1",SID+"|FCH|"+HALL+"|0",SID+"|FCH|"+HALL+"|01",SID+"|FCH|"+HALL))
                assertEquals(400,w.deliver(n,order,"fee",good).code(),order);
            assertEquals(400,w.deliver(n,SID+"|FCH|"+HALL+"|1","ownerfee",good).code());
            assertTrue(w.sent.isEmpty());
            assertEquals(200,w.pay(n,1,good).code());

            // The owner alone, whose payment has its own numbers.
            String alone=w.signed(n,List.of(coin),new Out(o-294,lock(OWNER_KEY)),new Out(in-o,lock(DEALER)),new Out(0,w.reference(n,SID,1,"ownerfee")));
            assertEquals(200,w.deliver(n,SID+"|FCH|"+SID+"|1","ownerfee",alone).code());
            w.mine(n,alone).round();
            assertEquals(0,w.debt(n).paid());
            assertEquals(2,w.book.snapshot().dealers().get(SID).left().get(n).nextOwner());
            assertEquals(0,w.book.snapshot().dealers().get(SID).left().get(n).owner());
            // Its coin is gone, so the payment signed before can never be mined.
            assertEquals(422,w.pay(n,1,good).code());
            String twice=w.fee(n,new Coin(deposits.get(1).txid(),0),1,h,o);
            assertEquals(422,w.pay(n,1,twice).code(),"the owner was paid already");
            assertEquals(200,w.pay(n,1,w.fee(n,new Coin(deposits.get(1).txid(),0),1,h,0)).code());
        }
    }

    @Test void aHallThatHasNotReadFarEnoughAsksForTheRecordLater() throws Exception {
        try (var w=new World(Network.BCH)) {
            String deposit=DogePairTest.pay(1,new Coin(digest("c"),0),new Out(FIRST_SWAP,lock(DEALER)));
            w.mine(Network.FCH,deposit).mine(Network.FCH,40).round();
            String raw=w.fee(Network.FCH,new Coin(id(deposit),0),1,500_000_000,0);
            assertEquals(503,w.pay(Network.FCH,1,raw).code(),"the payout may be in a block the hall has not read");
            w.mine(Network.BCH,w.payout(w.ledger.deposits().get(0),1)).mine(Network.BCH,5).scan();
            assertEquals(503,w.pay(Network.FCH,1,raw).code(),"read, but not counted yet");
            w.down=true;
            assertThrows(java.io.IOException.class,()->w.book.update(true,w.now));
            assertFalse(w.book.snapshot().certain());
            assertEquals(503,w.pay(Network.FCH,1,raw).code());
            w.down=false;
            w.book.update(true,w.now);
            assertEquals(200,w.pay(Network.FCH,1,raw).code());
            // A whole swap that was read after the last count.
            w.swap(Network.FCH,FIRST_SWAP,2);
            w.mine(Network.BCH,5).scan();
            String both=w.fee(Network.FCH,new Coin(id(deposit),0),1,1_000_000_000,0);
            assertEquals(503,w.pay(Network.FCH,1,both).code());
            w.book.update(true,w.now);
            assertEquals(200,w.pay(Network.FCH,1,both).code());
        }
    }

    @Test void onlyServedTimeCountsAndDoubtKeepsTheDealerListed() throws Exception {
        try (var w=due(Network.DOGE)) {
            // Four days without the hall serving: no time passes.
            for (int i=0;i<4*720;i++) { w.now+=120; w.book.update(false,w.now); }
            w.now+=4*86_400;
            w.book.update(true,w.now);
            assertEquals("DUE",w.debt(Network.FCH).state());
            w.serve(FeeBook.GRACE-3600);
            assertEquals("DUE",w.debt(Network.FCH).state());
            // The sources differ for longer than the hall trusts what it has.
            w.historiesDown=true;
            for (int i=0;i<200;i++) { w.now+=120; try { w.book.update(true,w.now); } catch (IllegalArgumentException expected) { /* said, and tried again */ } }
            assertEquals("DUE",w.debt(Network.FCH).state());
            assertEquals(1,w.listed(Map.of()));
            w.historiesDown=false;
            w.serve(1200);
            assertEquals("OVERDUE",w.debt(Network.FCH).state());
            // A transaction of the dealer that can't be read might be the payment.
            w.down=true;
            w.mine(Network.FCH,w.fee(Network.FCH,new Coin(w.ledger.deposits().get(0).txid(),0),1,1_000_000_000,0)).scan();
            assertThrows(java.io.IOException.class,()->w.book.update(true,w.now));
            assertEquals("DUE",w.debt(Network.FCH).state());
            w.down=false;
            w.book.update(true,w.now);
            assertEquals("ACCRUING",w.debt(Network.FCH).state());
        }
    }

    @Test void theTimeToSettleALossAfterAFreezeDoesNotCount() throws Exception {
        long day=86_400;
        try (var w=due(Network.DOGE)) {
            w.serve(2*day);
            w.now+=day/4;   // The sources failed for a while before.
            w.book.froze(w.now);
            // The operator takes half a day, then the hall reads again. A restart while frozen changes nothing.
            w.now+=day/4; w.book.froze(w.now);
            w.now+=day/4;
            w.serve(5*day/2);
            assertEquals("DUE",w.debt(Network.FCH).state(),"three days from the freeze are left out");
            w.close(); w.open();
            w.serve(day-3600);
            assertEquals("DUE",w.debt(Network.FCH).state(),"also after a restart");
            w.serve(2*3600);
            assertEquals("OVERDUE",w.debt(Network.FCH).state());
            assertEquals(0,w.listed(Map.of()));
        }
        for (String f:List.of("db","fees.db")) for (String x:List.of("","-wal","-shm")) Files.deleteIfExists(dir.resolve(f+x));
        try (var w=due(Network.DOGE)) {
            // Two freezes a day apart: four days are left out, none of them twice.
            w.serve(day);
            w.book.froze(w.now);
            w.serve(day);
            w.book.froze(w.now);
            w.serve(3*day+2*day-3600);
            assertEquals("DUE",w.debt(Network.FCH).state());
            w.serve(2*3600);
            assertEquals("OVERDUE",w.debt(Network.FCH).state());
        }
    }

    @Test void theRoundThatFreezesTellsTheFees() throws Exception {
        try (var w=due(Network.DOGE)) {
            w.serve(2*86_400);
            java.util.function.Consumer<Monitor.Health> after=Monitor.fees(new Monitor.Pair("",w.config,w.ledger,null,null,w.book),()->w.now);
            after.accept(new Monitor.Health("WATCH",false,true,false,"FROZEN",null,null,Map.of()));
            w.serve(2*86_400);
            // A failed source is no freeze.
            after.accept(new Monitor.Health("WATCH",false,true,false,"PAUSED",null,null,Map.of()));
            w.serve(86_400);
            assertEquals("DUE",w.debt(Network.FCH).state());
            w.serve(86_400+120);
            assertEquals("OVERDUE",w.debt(Network.FCH).state());
        }
    }

    @Test void aPaymentReadWhileTheFeesAreCountedLeavesThemInDoubt() throws Exception {
        try (var w=due(Network.DOGE)) {
            String raw=w.fee(Network.FCH,new Coin(w.ledger.deposits().get(0).txid(),0),1,1_000_000_000,0);
            w.now+=FeeBook.REFRESH;
            w.during=()->{ w.during=null; w.mine(Network.FCH,raw).scan(); return null; };
            w.book.update(true,w.now);
            assertFalse(w.book.snapshot().certain());
            w.book.update(true,w.now);
            assertTrue(w.book.snapshot().certain());
            assertEquals(1_000_000_000,w.debt(Network.FCH).paid());
        }
    }

    @Test void aFeeIsPayableOnceItsDepositCantBeReversed() throws Exception {
        for (Network n:List.of(Network.FCH,Network.BCH)) try (var w=new World(Network.BCH)) {
            String deposit=DogePairTest.pay(1,new Coin(digest("c"),0),new Out(FIRST_SWAP,lock(DEALER)));
            int depth=n==Network.FCH?30:10;
            w.mine(n,deposit).mine(n,3).round();
            w.mine(w.other(n),w.payout(w.ledger.deposits().get(0),1)).mine(w.other(n),20).mine(n,depth-5).round();
            assertEquals(List.of(500_000_000L,0L),List.of(w.debt(n).earned(),w.debt(n).payable()));
            w.mine(n,1).round();
            assertEquals(500_000_000,w.debt(n).payable());
        } finally { for (String f:List.of("db","fees.db")) for (String x:List.of("","-wal","-shm")) Files.deleteIfExists(dir.resolve(f+x)); }
    }

    @Test void nothingIsCollectedFromEarlierVersionsOrWithoutAMinimum() throws Exception {
        try (var w=due(Network.DOGE)) {
            var dealer=w.services.get(SID);
            w.services.put(SID,List.of(w.dealer("publish",100,Setup.DEALER_V5_DID,HALL,Map.of())));
            w.serve(FeeBook.REFRESH+120);
            assertEquals("NONE",w.debt(Network.FCH).state());
            assertEquals(1_000_000_000,w.debt(Network.FCH).payable(),"the debt stays on record");
            w.services.put(SID,dealer);
            w.services.put(HALL,List.of(w.hall("publish",100,HALL_KEY,Map.of("DOGE","100000000"))));
            w.serve(FeeBook.REFRESH+FeeBook.GRACE);
            assertEquals("NONE",w.debt(Network.FCH).state());
            assertEquals(1,w.listed(Map.of()));
            var old=w.hall("publish",100,HALL_KEY,w.minimums("1000000000"));
            old.setParams(Map.of("protocolDids",List.of(digest("an earlier hall version")),"feeMinimums",Map.of("FCH","1000000000")));
            w.services.put(HALL,List.of(old));
            w.serve(FeeBook.REFRESH+120);
            assertEquals("NONE",w.debt(Network.FCH).state());
        }
    }

    @Test void aChangedAddressOrMinimumCountsADayLater() throws Exception {
        try (var w=due(Network.DOGE)) {
            long h=w.tip.get(Network.FCH).height();
            // A new key and a minimum above the debt, published in the last block.
            w.services.get(HALL).add(w.hall("update",h,NEW_HALL_KEY,w.minimums("2000000000")));
            w.serve(FeeBook.REFRESH+120);
            assertEquals("DUE",w.debt(Network.FCH).state());
            Coin coin=new Coin(w.ledger.deposits().get(0).txid(),0);
            String before=w.fee(Network.FCH,coin,1,1_000_000_000,0);
            var outs=outs(before);
            outs[0]=new Out(outs[0].units(),lock(NEW_HALL_KEY));
            String after=w.signed(Network.FCH,List.of(coin),outs);
            assertEquals(422,w.pay(Network.FCH,1,after).code());
            assertEquals(200,w.pay(Network.FCH,1,before).code());
            w.mine(Network.FCH,FeeTerms.WAIT).round();
            assertEquals("ACCRUING",w.debt(Network.FCH).state());
            assertEquals(2_000_000_000L,w.debt(Network.FCH).minimum());
            assertEquals(200,w.pay(Network.FCH,1,after).code());
            assertEquals(200,w.pay(Network.FCH,1,before).code(),"signed while the old address applied");
            w.mine(Network.FCH,FeeTerms.WAIT+1).round();
            assertEquals(422,w.pay(Network.FCH,1,before).code());
            // Mined now, it pays nobody the hall knows: its number is used up, the debt stays.
            w.mine(Network.FCH,before).round();
            assertEquals(List.of(0L,1_000_000_000L,2L),List.of(w.debt(Network.FCH).paid(),w.debt(Network.FCH).payable(),w.debt(Network.FCH).nextNumber()));
        }
    }

    @Test void aDealerThatLeavesPaysTheRestWithoutTheMinimum() throws Exception {
        try (var w=new World(Network.DOGE)) {
            String deposit=w.swap(Network.FCH,FIRST_SWAP,1);
            w.mine(Network.DOGE,20).mine(Network.FCH,1);
            w.now=w.time.get(Network.FCH);
            w.round();
            assertEquals("ACCRUING",w.debt(Network.FCH).state());
            String next=digest("next hall");
            w.services.get(SID).add(w.dealer("update",w.tip.get(Network.FCH).height(),Setup.DEALER_V6_DID,next,Map.of()));
            w.services.put(next,List.of(w.hall("publish",100,NEW_HALL_KEY,w.minimums("1000000000"))));
            w.serve(FeeBook.REFRESH+120);
            var d=w.debt(Network.FCH);
            assertEquals("DUE",d.state());
            assertEquals(29_400,d.minimum(),"a payment the network takes at most 1% of");
            String raw=w.fee(Network.FCH,new Coin(id(deposit),0),1,500_000_000,0);
            assertEquals(200,w.pay(Network.FCH,1,raw).code());
            w.mine(Network.FCH,raw).round();
            assertEquals("CLOSED",w.debt(Network.FCH).state());
            assertEquals("ACCRUING",w.debt(Network.FCH,next).state());
        }
    }

    @Test void theOwnersPublishedAddressTakesTheFeeNeverTheVault() throws Exception {
        try (var w=due(Network.BCH)) {
            long h=w.tip.get(Network.FCH).height();
            var named=w.dealer("update",h-FeeTerms.WAIT,Setup.DEALER_V6_DID,HALL,Map.of("feeDestinations",Map.of("FCH",fid(CUSTOMER),"BCH",RegistrationCheck.address(Network.BCH,fid(VAULT)))));
            var d=w.config.dealer(SID);
            var own=List.of(w.services.get(SID).get(0),named);
            assertEquals(Set.of(lock(CUSTOMER),lock(OWNER_KEY)),FeeTerms.ownerScripts(own,d,Network.FCH,h));
            assertEquals(Set.of(lock(CUSTOMER)),FeeTerms.ownerScripts(own,d,Network.FCH,h+FeeTerms.WAIT+1));
            assertEquals(Set.of(),FeeTerms.ownerScripts(own,d,Network.BCH,h+FeeTerms.WAIT+1));
            for (Network n:Network.values()) assertEquals(lock(VAULT),FeeTerms.script(n,RegistrationCheck.address(n,fid(VAULT))));
            assertEquals(lock(VAULT),FeeTerms.script(Network.BCH,"bitcoincash:"+RegistrationCheck.address(Network.BCH,fid(VAULT))));
            for (String bad:List.of("",fid(VAULT).substring(1),doge(VAULT),fid(VAULT)+"1")) assertThrows(RuntimeException.class,()->FeeTerms.script(Network.FCH,bad),bad);
        }
    }

    @Test void aRenamedDogePaymentsFeeCountsUnderItsFirstId() throws Exception {
        try (var w=new World(Network.DOGE)) {
            Coin from=new Coin(digest("their coin"),0);
            Out to=new Out(FIRST_SWAP,lock(DEALER));
            String first=DogePairTest.pay(1,from,to), mined=DogePairTest.pay(7,from,to);
            w.mine(Network.DOGE,mined).mine(Network.DOGE,130).round();
            Event seen=w.ledger.deposits().get(0), named=seen.named(id(first));
            var j=new JsonObject();
            j.addProperty("network","FCH"); j.addProperty("order",named.id()); j.addProperty("action","pay");
            String payout=w.payout(named,1);
            j.addProperty("rawTx",payout); j.addProperty("deposit",first);
            assertEquals(200,w.http.deliverFrom(SID,j.toString().getBytes(StandardCharsets.UTF_8)).code());
            w.mine(Network.FCH,payout).mine(Network.FCH,40).round();
            assertEquals(500_000_000,w.debt(Network.DOGE).payable());
        }
    }

    @Test void aDealersHallFeeIsNoTopUp() {
        Config c=RelayTest.config(RelayTest.PILOT);
        String dealer=c.dealers().get(0).fch().dealer(), sid=c.dealers().get(0).sid();
        java.util.function.BiFunction<String,String,Cash> cash=(tx,issuer)->{ var x=new Cash(); x.setBirthTxId(tx); x.setIssuer(issuer); x.setOwner("hall"); return x; };
        var fee=cash.apply("a",dealer); var top=cash.apply("b",dealer); var other=cash.apply("c","customer"); var owner=cash.apply("d",dealer);
        var refs=Map.of("a",FeeTerms.digest(sid,Network.FCH,c.hallId(),3,"fee"),"c",FeeTerms.digest(sid,Network.FCH,c.hallId(),1,"fee"),
                "d",digest("something else"));
        List<String> asked=new ArrayList<>();
        var out=FeeSource.withoutFees(List.of(fee,top,other,owner),List.of(c),ids->{ asked.addAll(ids); return refs; });
        assertEquals(4,out.size(),"no row is dropped, or the scan would stop at a short page");
        assertEquals(Arrays.asList(null,dealer,"customer",dealer),out.stream().map(Cash::getIssuer).toList());
        assertEquals(List.of("a","b","d"),asked);
        assertThrows(IllegalStateException.class,()->FeeSource.withoutFees(List.of(cash.apply("a",dealer)),List.of(c),ids->{ throw new IllegalStateException(); }));
    }
}
