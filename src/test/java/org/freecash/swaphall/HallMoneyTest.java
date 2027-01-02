package org.freecash.swaphall;

import com.google.gson.*;
import core.crypto.KeyTools;
import data.feipData.Service;
import data.feipData.ServiceHistory;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import shade.bitcoinj159.core.ECKey;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.*;
import java.util.*;

import static org.freecash.swaphall.HallMoney.*;
import static org.freecash.swaphall.Model.*;
import static org.junit.jupiter.api.Assertions.*;

/** The hall's own payments on simulated chains (FBSP2V6, "The hall's own money"). The keys are public test keys. */
class HallMoneyTest {
    @TempDir Path dir;
    static final HexFormat HEX=HexFormat.of();
    static final byte[] KEY=HEX.parseHex("00".repeat(31)+"06"), OTHER=HEX.parseHex("00".repeat(31)+"07");
    static final String FID=fid(KEY), OWNER=fid(5), NICE="fapi.freecash.org", FAST="fapi.cid.cash";
    static final long FCH=100_000_000L, MIN=1_000_000, T=1_800_000_000L, HOUR=3600, DAY=86_400;

    static String fid(byte[] key) { return KeyTools.pubkeyToFchAddr(HEX.formatHex(ECKey.fromPrivate(key).getPubKey())); }
    static String fid(int k) { return KeyTools.pubkeyToFchAddr(FeeTest.pub(k)); }
    static Settings settings(String json) { return Settings.parse(JsonParser.parseString(json).getAsJsonObject(),EnumSet.allOf(Network.class)); }
    static final String SERVERS="\"fapi\":[\"fapi.freecash.org\",\"fapi.cid.cash\"]",
            SHARES="\"owner\":{\"FCH\":{\"from\":\"10\",\"keep\":\"1\"},\"DOGE\":{\"from\":\"1\",\"keep\":\"0\"}}";

    /** The chains as the hall's sources show them. A block takes only payments whose signatures verify. */
    final class World implements HallMoney.Source {
        final Map<Network,Long> tip=new EnumMap<>(Map.of(Network.FCH,5000L,Network.BCH,5000L,Network.DOGE,5000L));
        final Map<Network,Map<String,Long>> mined=new EnumMap<>(Network.class);
        final Map<String,String> raws=new LinkedHashMap<>();
        final Map<String,Long> credit=new HashMap<>(Map.of(NICE,FCH,FAST,FCH)), minimum=new HashMap<>(Map.of(NICE,MIN,FAST,MIN));
        final Map<String,String> payee=new HashMap<>();
        final List<String> sent=new ArrayList<>();
        final Set<Network> blind=EnumSet.noneOf(Network.class);
        String published=HEX.formatHex(ECKey.fromPrivate(KEY).getPubKey()), signer=OWNER;
        boolean refused, sendFails, sourcesDiffer, historyFails;
        long now=T;
        Config pair;
        HallMoney money;
        int funded;

        World(String json) throws Exception { this(json,Network.DOGE); }
        World(String json,Network quote) throws Exception {
            for (Network n:Network.values()) mined.put(n,new LinkedHashMap<>());
            Side q=FeeTest.side(quote);
            var start=Tips.of(new Head(4000,digest("a")),quote,new Head(4000,digest("b")));
            pair=new Config(FeeTest.HALL,List.of(OWNER),start,List.of(new Dealer(FeeTest.SID,OWNER,FeeTest.HALL,digest("terms"),20,5,
                    FeeTest.side(Network.FCH),quote==Network.BCH?q:null,quote==Network.DOGE?q:null)));
            open(json);
        }
        void open(String json) throws Exception { money=new HallMoney(settings(json),List.of(pair),KEY,dir,()->this,n->blind.contains(n)?null:tip.get(n)); }

        World fund(Network n,long units,long height) {
            String raw=DogePairTest.pay(1,new DogePairTest.Coin(digest("before"+funded++),0),new DogePairTest.Out(units,Relay.p2pkh(FID)));
            raws.put(DogePairTest.id(raw),raw);
            mined.get(n).put(DogePairTest.id(raw),height);
            return this;
        }
        /** Puts a payment into the next block, if it is a valid one. Returns its network fee. */
        long mine(Network n,String raw) {
            long fee=verified(n,raw);
            String id=DogePairTest.id(raw);
            tip.merge(n,1L,Long::sum);
            raws.put(id,raw);
            mined.get(n).put(id,tip.get(n));
            return fee;
        }
        long verified(Network n,String raw) {
            var tx=SignedSpend.decode(DogePairTest.id(raw),raw);
            // FCH's consensus: a node verifies every signature as Schnorr (freecash, VerifySignature).
            if (n==Network.FCH) for (var in:tx.getInputs()) assertEquals(65,in.getScriptBytes()[0],"FCH takes only Schnorr signatures");
            if (n!=Network.DOGE) return SignedSpend.verify(tx,raws).fee();
            long in=0;
            for (int i=0;i<tx.getInputs().size();i++) {
                var at=tx.getInput(i).getOutpoint();
                var coin=RawTx.parse(HEX.parseHex(raws.get(at.getHash().toString())),false).outputs().get((int)at.getIndex());
                byte[] unlock=tx.getInput(i).getScriptBytes();
                int size=unlock[0];
                byte[] pub=Arrays.copyOfRange(unlock,size+2,unlock.length);
                assertEquals(1,unlock[size]);
                assertEquals(coin.script(),SignedSpend.script(HEX.formatHex(pub)));
                assertTrue(SignedSpend.valid(tx.hashForSignature(i,HEX.parseHex(coin.script()),(byte)1).getBytes(),pub,Arrays.copyOfRange(unlock,1,size)));
                in+=coin.units();
            }
            return in-tx.getOutputSum().value;
        }
        World blocks(Network n,long count) { tip.merge(n,count,Long::sum); return this; }
        List<String> step(long seconds) throws Exception { now+=seconds; return money.step(now); }
        String last() { return sent.get(sent.size()-1); }
        /** The last payment's outputs: units by script. */
        Map<String,Long> paid() {
            Map<String,Long> out=new LinkedHashMap<>();
            for (var o:SignedSpend.outputs(SignedSpend.decode(DogePairTest.id(last()),last()))) assertNull(out.put(o.script(),o.amount()));
            return out;
        }
        JsonObject status() { return JSON.toJsonTree(money.status()).getAsJsonObject(); }

        @Override public List<HallMoney.Coin> coins(Network n) throws Exception {
            if (sourcesDiffer) throw new IOException("the sources differ");
            List<HallMoney.Coin> out=new ArrayList<>();
            Set<String> gone=new HashSet<>();
            for (String id:mined.get(n).keySet()) for (var in:RawTx.parse(HEX.parseHex(raws.get(id)),false).inputs()) gone.add(in.id()+":"+in.index());
            for (var e:mined.get(n).entrySet()) {
                var outs=RawTx.parse(HEX.parseHex(raws.get(e.getKey())),false).outputs();
                for (int i=0;i<outs.size();i++) if (outs.get(i).script().equals(Relay.p2pkh(FID)) && !gone.contains(e.getKey()+":"+i))
                    out.add(new HallMoney.Coin(e.getKey(),i,outs.get(i).units(),e.getValue()));
            }
            return out;
        }
        @Override public Map<String,Spent> spent(Network n,List<String> coins) {
            Map<String,Spent> out=new HashMap<>();
            for (var e:mined.get(n).entrySet()) for (var in:RawTx.parse(HEX.parseHex(raws.get(e.getKey())),false).inputs())
                if (coins.contains(in.id()+":"+in.index())) out.put(in.id()+":"+in.index(),new Spent(e.getKey(),e.getValue()));
            return out;
        }
        @Override public byte[] tx(Network n,String txid) { return HEX.parseHex(raws.get(txid)); }
        @Override public Server server(String host) {
            return new Server(payee.getOrDefault(host,ReadSession.FAPI.get(host).peer()),minimum.get(host),credit.get(host),refused);
        }
        @Override public List<ServiceHistory> history(String sid) throws Exception {
            assertEquals(FeeTest.HALL,sid);
            if (historyFails) throw new IllegalArgumentException("The FCH sources disagree on a service's history");
            var h=new ServiceHistory();
            h.setOp("publish"); h.setHeight(100L); h.setIndex(1); h.setTime(T); h.setSigner(signer); h.setDealerPubkey(published);
            return List.of(h);
        }
        @Override public String send(Network n,String raw) throws Exception {
            assertTrue(Files.readString(dir.resolve("payments-"+FID+".json")).contains(raw),"saved before it is sent");
            sent.add(raw);
            if (sendFails) throw new IOException("down");
            return DogePairTest.id(raw);
        }
        @Override public void close() {}
    }
    static String script(String host) { return Relay.p2pkh(ReadSession.FAPI.get(host).peer()); }

    @Test void aServerIsPaidItsMinimumOnceItsCreditIsBelowOnePercent() throws Exception {
        var w=new World("{"+SERVERS+"}").fund(Network.FCH,2*FCH,100);
        w.credit.put(FAST,MIN/100);
        assertEquals(List.of(),w.step(0));
        assertEquals(0,w.sent.size(),"exactly 1% is enough");
        w.credit.put(FAST,MIN/100-1);
        w.step(HOUR);
        assertEquals(1,w.sent.size());
        long fee=w.verified(Network.FCH,w.last());
        assertEquals(Map.of(script(FAST),MIN,Relay.p2pkh(FID),2*FCH-MIN-fee),w.paid());
        assertEquals(10+148+68,fee);

        // The same bytes until a block has it, and no second payment until it is deep and credited.
        w.step(600);
        assertEquals(w.sent.get(0),w.last());
        assertEquals(2,w.sent.size());
        w.mine(Network.FCH,w.last());
        w.step(600);
        assertTrue(w.status().getAsJsonObject("pending").get("mined").getAsBoolean());
        w.blocks(Network.FCH,28).step(600);
        assertTrue(w.status().has("pending"),"29 confirmations");
        w.blocks(Network.FCH,1).step(600);
        assertFalse(w.status().has("pending"));
        assertEquals(List.of(),w.step(600));
        assertTrue(w.step(HOUR).get(0).contains("has not credited"));
        w.step(2*DAY);
        assertEquals(2,w.sent.size(),"never paid twice for one missing credit");
        w.credit.put(FAST,MIN);
        assertEquals(List.of(),w.step(HOUR));
        w.credit.put(FAST,0L);
        w.step(HOUR);
        assertEquals(3,w.sent.size());
        assertNotEquals(w.sent.get(0),w.last());
    }

    @Test void oneServerIsPaidAtMostOnceADayAndNeverAboveTheLimit() throws Exception {
        var w=new World("{"+SERVERS+"}").fund(Network.FCH,2*FCH,100);
        w.credit.put(FAST,0L);
        w.step(0);
        w.mine(Network.FCH,w.last());
        w.credit.put(FAST,MIN);
        w.blocks(Network.FCH,30).step(HOUR);
        w.credit.put(FAST,0L);
        assertTrue(w.step(HOUR).get(0).contains("paid again tomorrow"));
        assertEquals(1,w.sent.size());
        w.step(DAY);
        assertEquals(2,w.sent.size());

        var x=new World("{"+SERVERS+"}"); // the same record: a payment is on its way
        assertTrue(x.status().has("pending"));
        Files.delete(dir.resolve("payments-"+FID+".json"));
        var y=new World("{"+SERVERS+"}").fund(Network.FCH,2*FCH,100);
        y.credit.put(FAST,0L);
        y.minimum.put(FAST,10_000_001L);
        assertTrue(y.step(0).get(0).contains("not paid automatically"));
        assertEquals(0,y.sent.size());
        y.minimum.put(FAST,10_000_000L);
        y.step(HOUR);
        assertEquals(10_000_000L,y.paid().get(script(FAST)));
    }

    @Test void onlyAllowedServersAtTheirPinnedAddress() throws Exception {
        var w=new World("{\"fapi\":[\"fapi.cid.cash\"]}").fund(Network.FCH,2*FCH,100);
        w.credit.put(NICE,0L);
        w.step(0);
        assertEquals(0,w.sent.size());
        w.credit.put(FAST,0L);
        w.payee.put(FAST,fid(9));
        assertTrue(w.step(HOUR).get(0).contains("another payment address"));
        assertEquals(0,w.sent.size());
        assertThrows(IllegalArgumentException.class,()->settings("{\"fapi\":[\"fapi.example.org\"]}"));
    }

    @Test void bothServersInOnePaymentOrTheLowerOneIfTheCoinsCoverOnlyOne() throws Exception {
        var w=new World("{"+SERVERS+"}").fund(Network.FCH,MIN+5000,100);
        w.credit.put(NICE,5L);
        w.credit.put(FAST,-5L);
        w.step(0);
        assertEquals(Map.of(script(FAST),MIN,Relay.p2pkh(FID),5000L-(10+148+68)),w.paid());
        w.mine(Network.FCH,w.last());
        w.credit.put(FAST,MIN);
        w.fund(Network.FCH,10*MIN,100).blocks(Network.FCH,30).step(HOUR);
        w.step(HOUR);
        assertEquals(MIN,w.paid().get(script(NICE)));
        Files.delete(dir.resolve("payments-"+FID+".json"));
        var x=new World("{"+SERVERS+"}").fund(Network.FCH,10*MIN,100);
        x.credit.put(NICE,0L);
        x.credit.put(FAST,0L);
        x.step(0);
        assertEquals(MIN,x.paid().get(script(NICE)));
        assertEquals(MIN,x.paid().get(script(FAST)));
    }

    @ParameterizedTest @EnumSource(names={"FCH","BCH","DOGE"}) void theOwnerGetsTheRestAboveTheThreshold(Network n) throws Exception {
        long rate=n==Network.DOGE?2000:1;
        var w=new World("{\"owner\":{\""+n+"\":{\"from\":\"10\",\"keep\":\"1\"}}}",n==Network.BCH?Network.BCH:Network.DOGE);
        w.fund(n,6*FCH,100).fund(n,4*FCH-1,200);
        w.step(0);
        assertEquals(0,w.sent.size(),"one unit short");
        w.fund(n,1,300).step(HOUR);
        long fee=w.verified(n,w.last());
        assertEquals(rate*(10+3*148+68),fee);
        assertEquals(Map.of(Relay.p2pkh(OWNER),9*FCH-fee,Relay.p2pkh(FID),FCH),w.paid());
        w.mine(n,w.last());
        w.blocks(n,Monitor.maxRollback(n)).step(HOUR);
        w.step(HOUR);
        assertEquals(1,w.sent.size());
        assertEquals(FCH,w.status().getAsJsonObject("holds").get(n.name()).getAsLong());
    }

    @Test void nothingIsKeptWhereTheFloatIsZero() throws Exception {
        var w=new World("{"+SHARES+"}").fund(Network.DOGE,FCH,100);
        w.step(0);
        assertEquals(Map.of(Relay.p2pkh(OWNER),FCH-2000*(10+148+34)),w.paid());
    }

    @Test void onlyCoinsNoReorganizationCanTakeAwayAreSpent() throws Exception {
        for (Network n:List.of(Network.FCH,Network.DOGE)) {
            var w=new World("{"+SHARES+"}");
            long depth=Monitor.maxRollback(n);
            w.fund(n,20*FCH,5000-depth+2).step(0);
            assertEquals(0,w.sent.size());
            w.blocks(n,1).step(HOUR);
            assertEquals(1,w.sent.size());
            Files.delete(dir.resolve("payments-"+FID+".json"));
        }
    }

    @Test void theOwnersAddressComesFromTheChain() throws Exception {
        var w=new World("{"+SHARES+"}").fund(Network.FCH,20*FCH,100);
        w.historyFails=true;
        assertTrue(w.step(0).get(0).contains("disagree"));
        w.historyFails=false;
        w.published=FeeTest.pub(7);
        assertTrue(w.step(HOUR).get(0).contains("names another key"));
        w.published=HEX.formatHex(ECKey.fromPrivate(KEY).getPubKey());
        w.signer=FID;
        assertTrue(w.step(HOUR).get(0).contains("hall key itself"));
        for (int role:new int[]{11,12,13}) {
            w.signer=fid(role);
            assertTrue(w.step(HOUR).get(0).contains("dealer's address"));
        }
        assertEquals(0,w.sent.size());
        w.signer=fid(9);
        w.step(HOUR);
        assertTrue(w.paid().containsKey(Relay.p2pkh(fid(9))));
    }

    @Test void onePaymentAtATimeOnAllChains() throws Exception {
        var w=new World("{"+SERVERS+","+SHARES+"}").fund(Network.FCH,20*FCH,100).fund(Network.FCH,20*FCH,100).fund(Network.DOGE,5*FCH,100);
        w.credit.put(FAST,0L);
        w.step(0);
        assertTrue(w.paid().containsKey(script(FAST)),"the costs come first");
        for (int i=0;i<5;i++) w.step(600);
        assertEquals(1,new HashSet<>(w.sent).size());
        w.mine(Network.FCH,w.last());
        w.credit.put(FAST,MIN);
        w.blocks(Network.FCH,29).step(600);
        // Settled, and the next one starts in the same look.
        assertEquals(2,new HashSet<>(w.sent).size());
        assertTrue(w.paid().containsKey(Relay.p2pkh(OWNER)));
    }

    @Test void aRestartRepeatsTheSavedBytesAndNeverStartsOver() throws Exception {
        var w=new World("{"+SHARES+"}").fund(Network.FCH,20*FCH,100);
        w.sendFails=true;
        w.step(0);
        String first=w.last();
        w.open("{"+SHARES+"}");
        w.fund(Network.FCH,30*FCH,100).step(600);
        assertEquals(first,w.last());
        assertEquals(1,new HashSet<>(w.sent).size());
        assertTrue(w.step(2*HOUR).get(0).contains("still not mined"));
        Files.writeString(dir.resolve("payments-"+FID+".json"),"{");
        assertThrows(IOException.class,()->w.open("{"+SHARES+"}"));
    }

    @Test void nothingIsSentThatTheDiskDidNotTake() throws Exception {
        var w=new World("{"+SHARES+"}").fund(Network.FCH,20*FCH,100).fund(Network.DOGE,20*FCH,100);
        Path block=dir.resolve("payments-"+FID+".json.tmp");
        Files.createDirectory(block);
        assertThrows(IOException.class,()->w.step(0));
        assertThrows(IOException.class,()->w.step(600));
        assertEquals(0,w.sent.size());
        Files.delete(block);
        w.step(600);
        assertEquals(1,w.sent.size());
        // The payment decided first, in FCH, where one coin is kept: the DOGE one did not take its place.
        assertEquals(FCH,w.paid().get(Relay.p2pkh(FID)));
    }

    @Test void aChainStillCatchingUpIsLookedAtAgainSoon() throws Exception {
        var w=new World("{"+SHARES+"}").fund(Network.FCH,20*FCH,100);
        w.blind.add(Network.FCH);
        w.step(0);
        w.blind.clear();
        w.step(600);
        assertEquals(1,w.sent.size());
    }

    @Test void aDogePaymentMinedUnderAnotherIdIsTheSamePayment() throws Exception {
        var w=new World("{"+SHARES+"}").fund(Network.DOGE,5*FCH,100);
        w.step(0);
        String raw=w.last();
        // Another signature encoding: same coins and outputs, another ID.
        var tx=SignedSpend.decode(DogePairTest.id(raw),raw);
        int at=(4+1+36+1+1+4+1)*2; // inside the first signature
        String changed=raw.substring(0,at)+(raw.charAt(at)=='0'?'1':'0')+raw.substring(at+1);
        String id=DogePairTest.id(changed);
        assertNotEquals(DogePairTest.id(raw),id);
        assertEquals(1,tx.getInputs().size());
        w.raws.put(id,changed);
        w.tip.merge(Network.DOGE,1L,Long::sum);
        w.mined.get(Network.DOGE).put(id,w.tip.get(Network.DOGE));
        w.blocks(Network.DOGE,119);
        assertEquals(List.of(),w.step(600));
        assertFalse(w.status().has("pending"));
        assertTrue(Files.readString(dir.resolve("payments.jsonl")).contains(id));
    }

    @Test void anFchPaymentWithTheWrongKindOfSignatureIsSignedAgain() throws Exception {
        var w=new World("{"+SERVERS+"}").fund(Network.FCH,2*FCH,100);
        w.credit.put(FAST,0L);
        w.credit.put(NICE,0L);
        w.step(0);
        var c=RawTx.parse(HEX.parseHex(w.last()),false).inputs().get(0);
        String old=DogePairTest.pay(1,new DogePairTest.Coin(c.id(),c.index()),new DogePairTest.Out(FCH,script(FAST)));
        Path file=dir.resolve("payments-"+FID+".json");
        var saved=JSON.fromJson(Files.readString(file),JsonObject.class);
        saved.getAsJsonObject("pending").addProperty("hex",old);
        saved.getAsJsonObject("pending").addProperty("txid",DogePairTest.id(old));
        Files.writeString(file,JSON.toJson(saved));
        w.open("{"+SERVERS+"}");
        assertEquals(List.of(),w.step(600));
        assertFalse(w.sent.contains(old));
        assertEquals(2,w.sent.size());
        assertEquals(List.of(MIN,MIN),List.of(w.paid().get(script(FAST)),w.paid().get(script(NICE))));
        assertTrue(Files.readString(dir.resolve("payments.jsonl")).contains("\"DROPPED\""));
        w.mine(Network.FCH,w.last());
        w.step(600);
        assertTrue(w.status().getAsJsonObject("pending").get("mined").getAsBoolean());
    }

    @Test void anotherSpenderOfTheKeyIsReportedOnceItIsFinal() throws Exception {
        var w=new World("{"+SERVERS+"}").fund(Network.FCH,2*FCH,100);
        w.credit.put(FAST,0L);
        w.step(0);
        var c=RawTx.parse(HEX.parseHex(w.last()),false).inputs().get(0);
        String raw=DogePairTest.pay(2,new DogePairTest.Coin(c.id(),c.index()),new DogePairTest.Out(FCH,Relay.p2pkh(fid(9))));
        w.raws.put(DogePairTest.id(raw),raw);
        w.tip.merge(Network.FCH,1L,Long::sum);
        w.mined.get(Network.FCH).put(DogePairTest.id(raw),w.tip.get(Network.FCH));
        w.step(600);
        assertEquals(1,w.sent.size());
        assertTrue(w.status().has("pending"));
        w.blocks(Network.FCH,29).fund(Network.FCH,2*FCH,100);
        assertTrue(w.step(600).stream().anyMatch(p->p.contains("Who else holds the hall key")));
        // The server never got that payment, so the next one is due at once.
        assertEquals(2,w.sent.size());
    }

    @Test void nothingMovesWhileTheHallCannotVouchForAChain() throws Exception {
        var w=new World("{"+SERVERS+","+SHARES+"}").fund(Network.FCH,20*FCH,100).fund(Network.DOGE,5*FCH,100);
        w.credit.put(FAST,0L);
        w.blind.add(Network.FCH);
        w.step(0);
        assertEquals(Map.of(Relay.p2pkh(OWNER),5*FCH-2000*192),w.paid());
        w.blind.add(Network.DOGE);
        w.step(600);
        assertEquals(1,w.sent.size());
        Files.delete(dir.resolve("payments-"+FID+".json"));
        var x=new World("{"+SHARES+"}").fund(Network.FCH,20*FCH,100);
        x.sourcesDiffer=true;
        assertTrue(x.step(0).get(0).contains("the sources differ"));
        assertEquals(0,x.sent.size());
    }

    @Test void aPaymentThatCostsMoreThanOnePercentWaits() throws Exception {
        var w=new World("{\"owner\":{\"DOGE\":{\"from\":\"0.1\",\"keep\":\"0\"}}}");
        w.fund(Network.DOGE,FCH*384/1000,100);
        assertTrue(w.step(0).get(0).contains("more than 1%"));
        w.fund(Network.DOGE,FCH,100).step(HOUR);
        assertEquals(1,w.sent.size());
    }

    @Test void withoutMoneyOrCreditTheHallReadsAsBefore() throws Exception {
        var w=new World("{"+SERVERS+"}");
        assertTrue(w.money.usable());
        assertArrayEquals(KEY,w.money.key());
        w.money.refused();
        assertFalse(w.money.usable());
        w.credit.put(FAST,-500L);
        w.refused=true;
        assertTrue(w.step(0).get(0).contains("deposit to "+FID));
        assertFalse(w.money.usable());
        w.refused=false;
        w.step(600);
        assertTrue(w.money.usable());
        assertFalse(new World("{"+SHARES+"}").money.usable(),"no server allowed: no reads under the hall key");
    }

    @Test void theSettingsAreExactAndOffByDefault() throws Exception {
        assertNull(HallMoney.read(dir,EnumSet.allOf(Network.class)));
        Files.writeString(dir.resolve("payments.json"),"{}");
        assertNull(HallMoney.read(dir,EnumSet.allOf(Network.class)));
        Files.writeString(dir.resolve("payments.json"),"{"+SERVERS+","+SHARES+"}");
        var s=HallMoney.read(dir,EnumSet.of(Network.FCH,Network.DOGE));
        assertEquals(new Share(10*FCH,FCH),s.owner().get(Network.FCH));
        assertEquals(List.of(NICE,FAST),s.fapi());
        assertThrows(IllegalArgumentException.class,()->HallMoney.read(dir,EnumSet.of(Network.FCH,Network.BCH)),"no DOGE pair");
        for (String bad:List.of("{\"owners\":{}}","{\"owner\":{\"FCH\":{\"from\":\"10\"}}}","{\"owner\":{\"FCH\":{\"from\":10,\"keep\":\"1\"}}}",
                "{\"owner\":{\"FCH\":{\"from\":\"1\",\"keep\":\"1\"}}}","{\"owner\":{\"FCH\":{\"from\":\"10\",\"keep\":\"1\",\"to\":\"x\"}}}",
                "{\"owner\":{\"FCH\":{\"from\":\"0.000000001\",\"keep\":\"0\"}}}","{\"fapi\":[\"fapi.cid.cash\",\"fapi.cid.cash\"]}"))
            assertThrows(RuntimeException.class,()->settings(bad),bad);
    }

    @Test void theHallKeyIsNoDealersAddress() throws Exception {
        var w=new World("{"+SHARES+"}");
        byte[] dealer=HEX.parseHex("00".repeat(31)+"0b");
        assertThrows(IllegalArgumentException.class,()->new HallMoney(settings("{"+SHARES+"}"),List.of(w.pair),dealer,dir,()->w,n->1L));
    }

    @Test void theSignerRefusesAWrongFee() throws Exception {
        var m=new World("{"+SHARES+"}").money;
        var coin=new HallMoney.Coin(digest("x"),0,FCH,1);
        var to=Relay.p2pkh(OWNER);
        long fee=m.fee(Network.FCH,1,1);
        assertNotNull(m.sign(Network.FCH,List.of(coin),List.of(new SignedSpend.Output(FCH-fee,to))));
        assertThrows(IllegalArgumentException.class,()->m.sign(Network.FCH,List.of(coin),List.of(new SignedSpend.Output(FCH-fee+1,to))));
        assertThrows(IllegalArgumentException.class,()->m.sign(Network.FCH,List.of(coin),List.of(new SignedSpend.Output(FCH/2,to))));
        assertThrows(IllegalArgumentException.class,()->m.sign(Network.FCH,List.of(coin,coin),List.of(new SignedSpend.Output(2*FCH-m.fee(Network.FCH,2,1),to))));
    }

    @Test void aServersPublishedTerms() throws Exception {
        var s=new Service();
        s.setDealer(ReadSession.FAPI.get(FAST).peer());
        s.setCurrency("FCH");
        s.setMinPayment("0.01");
        assertEquals(new Server(s.getDealer(),MIN,7L,false),HallMoneySource.server(FAST,s,7L,false));
        s.setMinPayment("a lot");
        assertThrows(IOException.class,()->HallMoneySource.server(FAST,s,7L,false));
        s.setMinPayment("0.01");
        s.setCurrency("doge");
        assertThrows(IOException.class,()->HallMoneySource.server(FAST,s,7L,false));
        assertThrows(IOException.class,()->HallMoneySource.server(FAST,null,7L,false));
    }

    @Test void onlyTheServerItselfShowsThePayments() throws Exception {
        var w=new World("{"+SHARES+"}");
        assertFalse(HallHttp.publicPath("/payments"));
        try (var db=new Ledger(dir.resolve("db"),w.pair,true);
             var http=new HallHttp(db,0,Map.of(),java.time.Clock.systemUTC(),()->new Monitor.Health("WATCH",false,true,true,"CURRENT",null,null,Map.of()))) {
            http.start();
            var url=java.net.URI.create("http://127.0.0.1:"+http.port()+"/payments");
            var client=java.net.http.HttpClient.newHttpClient();
            var ask=java.net.http.HttpRequest.newBuilder(url).build();
            assertEquals(404,client.send(ask,java.net.http.HttpResponse.BodyHandlers.ofString()).statusCode());
            http.withMoney(w.money::status);
            String body=client.send(ask,java.net.http.HttpResponse.BodyHandlers.ofString()).body();
            assertTrue(body.contains(FID));
            assertFalse(body.contains(HEX.formatHex(KEY)));
            assertEquals(404,http.answer("/payments",null).code());
        }
    }
}
