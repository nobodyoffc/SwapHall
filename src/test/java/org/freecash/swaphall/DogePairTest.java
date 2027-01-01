package org.freecash.swaphall;

import com.google.gson.*;
import core.crypto.KeyTools;
import fapi.FapiCode;
import fapi.message.FapiRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.freecash.swaphall.Model.*;
import static org.freecash.swaphall.MonitorSources.*;
import static org.junit.jupiter.api.Assertions.*;

/** The FCH/DOGE pair on a simulated DOGE chain that two operators serve. */
class DogePairTest {
    @TempDir Path dir;
    static final HexFormat HEX=HexFormat.of();
    static final String DEALER="0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798",
            VAULT="02c6047f9441ed7d6d3045406e95c07cd85c778e4b8cef3ca7abac09b95c709ee5",
            RECOVERY="02f9308a019258c31049344f85f89d5229b531c845836f99b08601f113bce036f9",
            CUSTOMER="02e493dbf1c10d80f3581e4904930b1404cc6c13900ee0758474fa94abe8c4cd13";
    static final String HALL=digest("hall"), OWNER="owner", SID=digest("doge dealer");
    static final long DOGE=100_000_000L;

    static String fid(String pub) { return KeyTools.pubkeyToFchAddr(pub); }
    static String doge(String pub) { return RegistrationCheck.address(Network.DOGE,fid(pub)); }
    static String lock(String pub) { return Relay.p2pkh(fid(pub)); }
    static String le(long v,int bytes) {
        var b=new StringBuilder();
        for (int i=0;i<bytes;i++) b.append(String.format("%02x",v>>8*i&0xff));
        return b.toString();
    }
    static String reversed(String id) {
        var b=new StringBuilder();
        for (int i=62;i>=0;i-=2) b.append(id,i,i+2);
        return b.toString();
    }
    static String id(String raw) { return BlockProof.hash(HEX.parseHex(raw)); }
    record Coin(String txid,int index) {}
    record Out(long units,String script) {}
    /** A signed-looking transaction: the hall checks a signature's form and key, the dealer its validity. */
    static String tx(String key,int sigByte,int hashType,List<Coin> coins,Out... outs) {
        var b=new StringBuilder("01000000"+le(coins.size(),1));
        for (Coin c:coins) {
            String sig="30"+"44"+"0220"+String.format("%02x",sigByte).repeat(32)+"0220"+"22".repeat(32);
            String unlock=le(sig.length()/2+1,1)+sig+le(hashType,1)+"21"+key;
            b.append(reversed(c.txid())).append(le(c.index(),4)).append(le(unlock.length()/2,1)).append(unlock).append("ffffffff");
        }
        b.append(le(outs.length,1));
        for (Out o:outs) b.append(le(o.units(),8)).append(le(o.script().length()/2,1)).append(o.script());
        return b.append("00000000").toString();
    }
    static String pay(int sig,Coin coin,Out... outs) { return tx(CUSTOMER,sig,1,List.of(coin),outs); }

    /** Blocks by height; each holds raw transactions after a block reward. */
    static final class Chain {
        record Block(Head head,String header,List<String> ids,String parent,long time) {}
        final TreeMap<Long,Block> blocks=new TreeMap<>();
        final Map<String,String> raws=new HashMap<>();
        final Map<String,Long> heights=new HashMap<>();
        Chain(long first) {
            String parent=digest("before");
            blocks.put(first-1,new Block(new Head(first-1,parent),"",List.of(),"",0));
        }
        Head tip() { return blocks.lastEntry().getValue().head(); }
        Head at(long h) { return blocks.get(h).head(); }
        void add(String... txs) { fork("",txs); }
        void fork(String salt,String... txs) {
            long h=blocks.lastKey()+1;
            // A block reward names no coin and pays someone else.
            String reward="01000000"+"01"+"00".repeat(32)+"ffffffff"+"05"+le(h,4)+String.format("%02x",salt.hashCode()&0xff)+"ffffffff"
                    +"01"+le(DOGE,8)+"19"+lock(CUSTOMER)+"00000000";
            List<String> ids=new ArrayList<>();
            for (String raw:concat(reward,txs)) { ids.add(id(raw)); raws.put(id(raw),raw); heights.put(id(raw),h); }
            long time=1_800_000_000L+h*60;
            String parent=tip().hash();
            String header=HEX.formatHex(BlockProof.headerBytes("00620104",parent,BlockProof.root(ids),time,1,h));
            blocks.put(h,new Block(new Head(h,BlockProof.rawHeader(header).hash()),header,ids,parent,time));
        }
        void drop(long from) {
            for (long h=blocks.lastKey();h>=from;h--) blocks.remove(h).ids().forEach(heights::remove);
        }
        private static List<String> concat(String a,String[] b) { var l=new ArrayList<>(List.of(a)); l.addAll(List.of(b)); return l; }
        JsonArray history(String scriptHash) {
            var out=new JsonArray();
            heights.entrySet().stream().sorted(Map.Entry.<String,Long>comparingByValue().thenComparing(Map.Entry.comparingByKey())).forEach(e->{
                var t=RawTx.parse(HEX.parseHex(raws.get(e.getKey())),false);
                Set<String> scripts=new HashSet<>();
                t.outputs().forEach(o->scripts.add(o.script()));
                for (var i:t.inputs()) if (raws.containsKey(i.id())) scripts.add(RawTx.parse(HEX.parseHex(raws.get(i.id())),false).outputs().get(i.index()).script());
                if (scripts.stream().anyMatch(s->hash(s).equals(scriptHash))) {
                    var row=new JsonObject(); row.addProperty("tx_hash",e.getKey()); row.addProperty("height",e.getValue()); out.add(row);
                }
            });
            return out;
        }
        static String hash(String script) {
            try {
                byte[] h=java.security.MessageDigest.getInstance("SHA-256").digest(HEX.parseHex(script));
                for (int i=0,j=31;i<j;i++,j--) { byte t=h[i]; h[i]=h[j]; h[j]=t; }
                return HEX.formatHex(h);
            } catch (Exception e) { throw new AssertionError(e); }
        }
        JsonObject merkle(String id,long height) {
            List<String> level=blocks.get(height).ids(), path=new ArrayList<>();
            int pos=level.indexOf(id), at=pos;
            while (level.size()>1) {
                path.add(level.get(Math.min(at^1,level.size()-1)));
                List<String> next=new ArrayList<>();
                for (int i=0;i<level.size();i+=2)
                    next.add(BlockProof.branch(level.get(i),0,List.of(level.get(Math.min(i+1,level.size()-1)))));
                level=next; at/=2;
            }
            var row=new JsonObject();
            row.addProperty("block_height",height); row.addProperty("pos",pos); row.add("merkle",JSON.toJsonTree(path));
            return row;
        }
    }

    /** One operator: a line-based JSON-RPC server that answers pipelined requests out of order. */
    static final class Operator implements AutoCloseable {
        final ServerSocket socket=new ServerSocket(0,8,InetAddress.getLoopbackAddress());
        final Chain chain;
        final Set<String> hidden=ConcurrentHashMap.newKeySet();
        final Map<String,String> altered=new ConcurrentHashMap<>();
        final List<String> sent=new CopyOnWriteArrayList<>();
        volatile boolean down, badProof, refuses, wrongHash;
        final List<String> asked=new CopyOnWriteArrayList<>();
        final Set<Socket> clients=ConcurrentHashMap.newKeySet();
        Operator(Chain chain) throws IOException {
            this.chain=chain;
            var t=new Thread(()->{
                while (!socket.isClosed()) {
                    try { Socket s=socket.accept(); var one=new Thread(()->{ try (s) { serve(s); } catch (IOException ignored) {} }); one.setDaemon(true); one.start(); }
                    catch (IOException ignored) {}
                }
            });
            t.setDaemon(true);
            t.start();
        }
        private void serve(Socket s) throws IOException {
            if (down) return;
            clients.add(s);
            var in=new BufferedReader(new InputStreamReader(s.getInputStream(),StandardCharsets.UTF_8));
            for (String line;(line=in.readLine())!=null;) {
                List<String> batch=new ArrayList<>(List.of(line));
                while (in.ready()) batch.add(in.readLine());
                Collections.reverse(batch);
                var out=new StringBuilder();
                for (String l:batch) {
                    out.append("{\"jsonrpc\":\"2.0\",\"method\":\"blockchain.headers.subscribe\",\"params\":[{}]}\n");
                    out.append(answer(JsonParser.parseString(l).getAsJsonObject())).append('\n');
                }
                s.getOutputStream().write(out.toString().getBytes(StandardCharsets.UTF_8));
                s.getOutputStream().flush();
            }
        }
        private JsonArray kept(String scriptHash) {
            var kept=new JsonArray();
            for (var e:chain.history(scriptHash)) if (!hidden.contains(e.getAsJsonObject().get("tx_hash").getAsString())) kept.add(e);
            return kept;
        }
        private synchronized JsonObject answer(JsonObject call) {
            var p=call.getAsJsonArray("params");
            var r=new JsonObject();
            r.add("id",call.get("id"));
            asked.add(call.get("method").getAsString());
            JsonElement result=refuses?null:switch (call.get("method").getAsString()) {
                case "server.version" -> JsonParser.parseString("['ElectrumX','1.4']");
                case "blockchain.headers.subscribe" -> JsonParser.parseString("{'height':"+chain.tip().height()+",'hex':'"+header(chain.tip().height())+"'}");
                case "blockchain.block.header" -> new JsonPrimitive(header(p.get(0).getAsLong()));
                case "blockchain.block.headers" -> {
                    // A server may give fewer than asked.
                    long from=p.get(0).getAsLong(), n=Math.min(Math.min(p.get(1).getAsLong(),25),chain.tip().height()-from+1);
                    var hex=new StringBuilder();
                    for (long i=0;i<n;i++) hex.append(header(from+i));
                    var row=new JsonObject(); row.addProperty("hex",hex.toString()); row.addProperty("count",n); row.addProperty("max",2016);
                    yield row;
                }
                case "blockchain.scripthash.get_history" -> kept(p.get(0).getAsString());
                case "blockchain.scripthash.subscribe" -> {
                    var kept=kept(p.get(0).getAsString());
                    yield kept.isEmpty()?JsonNull.INSTANCE:new JsonPrimitive(wrongHash?digest("wrong"):BchElectrum.fingerprint(kept));
                }
                case "blockchain.transaction.get" -> {
                    String id=p.get(0).getAsString(), raw=altered.getOrDefault(id,chain.raws.get(id));
                    yield raw==null?null:new JsonPrimitive(raw);
                }
                case "blockchain.transaction.get_merkle" -> {
                    var m=chain.merkle(p.get(0).getAsString(),p.get(1).getAsLong());
                    if (badProof) m.getAsJsonArray("merkle").set(0,new JsonPrimitive(digest("elsewhere")));
                    yield m;
                }
                case "blockchain.transaction.broadcast" -> {
                    String raw=p.get(0).getAsString();
                    if (chain.raws.containsKey(id(raw))) yield null;
                    sent.add(raw);
                    chain.raws.put(id(raw),raw);
                    yield new JsonPrimitive(id(raw));
                }
                default -> null;
            };
            if (result==null) r.add("error",JsonParser.parseString("{'code':2,'message':'refused'}")); else r.add("result",result);
            return r;
        }
        // The proof of merge mining follows the 80 bytes: a block reward, its block, two branches and the other header.
        private String header(long h) {
            return chain.blocks.get(h).header()+"01000000"+"01"+"00".repeat(32)+"ffffffff"+"02abcd"+"ffffffff"+"01"+le(5,8)+"0151"+"00000000"
                    +"11".repeat(32)+"02"+"22".repeat(64)+le(1,4)+"01"+"33".repeat(32)+le(0,4)+"44".repeat(80);
        }
        void hangUp() { clients.forEach(s->{ try { s.close(); } catch (IOException ignored) {} }); clients.clear(); }
        BchElectrum open() {
            Head check=chain.at(FIRST);
            return new BchElectrum(List.of("localhost:"+socket.getLocalPort()),BchElectrumTest.PLAIN,DOGE_QUERIES,check.height(),check.hash(),true);
        }
        @Override public void close() throws IOException { socket.close(); }
    }

    static final long FIRST=1000;
    static final Set<String> WATCHES=Set.of(doge(DEALER),doge(VAULT),doge(RECOVERY));

    /** A chain whose block 1001 gives the customer, the dealer and the vault their coins. */
    static Chain chain() {
        Chain c=new Chain(FIRST);
        c.add();
        c.add(funding());
        return c;
    }
    static String funding() {
        return pay(9,new Coin(digest("far"),0),new Out(900*DOGE,lock(CUSTOMER)),new Out(2000*DOGE,lock(DEALER)),
                new Out(5000*DOGE,lock(VAULT)));
    }

    @Test void readsPaymentsFromTwoOperatorsAndProvesEachOne() throws Exception {
        Chain c=chain();
        Head after=c.tip();
        String deposit=pay(1,new Coin(id(funding()),0),new Out(500*DOGE,lock(DEALER)),new Out(399*DOGE,lock(CUSTOMER)));
        c.add(deposit);
        String payout=tx(DEALER,2,1,List.of(new Coin(id(funding()),1)),new Out(100*DOGE,lock(CUSTOMER)),new Out(1899*DOGE,lock(DEALER)));
        c.add(pay(3,new Coin(id(deposit),1),new Out(1,lock(CUSTOMER))),payout);
        for (int i=0;i<70;i++) c.add();
        try (var one=new Operator(c);var two=new Operator(c);var a=one.open();var b=two.open()) {
            // More blocks than one batch of requests, answered in reverse with notices between.
            Window w=new DogeHistory(a,b,after.height()+60).read(after,WATCHES);
            assertEquals(60,w.frames().size());
            assertEquals(c.at(after.height()+60),w.tip());
            assertEquals(List.of(new Movement(id(deposit),1,List.of(),List.of(new Leg(0,doge(DEALER),500*DOGE)),RawTx.print(HEX.parseHex(deposit)))),
                    w.frames().get(0).transactions());
            var out=w.frames().get(1).transactions().get(0);
            assertEquals(2,out.position());
            assertEquals(List.of(new Leg(0,doge(DEALER),2000*DOGE)),out.inputs());
            assertEquals(List.of(new Leg(1,doge(DEALER),1899*DOGE)),out.outputs());

            // One operator leaves a payment out, gives another transaction's bytes, or a wrong proof.
            two.hidden.add(id(deposit));
            assertThrows(IllegalArgumentException.class,()->new DogeHistory(a,b,after.height()+2).read(after,WATCHES));
            two.hidden.clear();
            one.altered.put(id(funding()),funding().replace(le(2000*DOGE,8),le(3000*DOGE,8)));
            assertThrows(IllegalArgumentException.class,()->new DogeHistory(a,b,after.height()+2).read(after,WATCHES));
            one.altered.clear();
            one.badProof=true;
            assertThrows(IllegalArgumentException.class,()->new DogeHistory(a,b,after.height()+2).read(after,WATCHES));
            one.badProof=false;
            assertThrows(Fork.class,()->new DogeHistory(a,b,after.height()+2).read(new Head(after.height(),digest("other")),WATCHES));
        }
        // Different blocks at one height are a conflict, not an invalid answer.
        Chain other=chain();
        other.fork("fork");
        try (var one=new Operator(c);var two=new Operator(other);var a=one.open();var b=two.open()) {
            assertThrows(BlockConflict.class,()->new DogeHistory(a,b,after.height()+1).read(after,WATCHES));
        }
    }

    @Test void aRoundCatchesUpInSeveralWindowsAndSettlesOnTheLowerTip() throws Exception {
        Chain c=chain();
        Head after=c.tip();
        for (int i=0;i<150;i++) c.add();
        var pool=Executors.newFixedThreadPool(2);
        try (var one=new Operator(c);var two=new Operator(c)) {
            var trace=new Trace();
            try (var a=one.open();var b=two.open()) {
                var got=MonitorSources.doge(pool,after,WATCHES,trace,List.of("a","b"),a,b);
                assertEquals(c.tip(),got.window().tip());
                assertEquals(150,got.window().frames().size());
                assertEquals(List.of(0,0),trace.samples.stream().map(Sample::failures).toList());
            }
            two.down=true;
            var failed=new Trace();
            try (var a=one.open();var b=two.open()) {
                assertThrows(BchProviders.Unavailable.class,()->MonitorSources.doge(pool,after,WATCHES,failed,List.of("a","b"),a,b));
            }
            assertEquals("DOGE_ELECTRUM_UNAVAILABLE",failed.failureCode);
            assertEquals("b",failed.failedOperation);
            assertEquals(List.of(0,1),failed.samples.stream().map(Sample::failures).toList());
        } finally { pool.shutdownNow(); }
    }

    static Side side(Network n,int depth,long rate,long min,long... units) {
        return new Side(RegistrationCheck.address(n,fid(DEALER)),RegistrationCheck.address(n,fid(VAULT)),
                RegistrationCheck.address(n,fid(RECOVERY)),units[0],units[1],0,depth,rate,min,2000);
    }
    static final Head FCH_START=new Head(50,digest("fch start"));
    static Config config(Head start) {
        return new Config(HALL,List.of(OWNER),Tips.of(FCH_START,Network.DOGE,start),List.of(new Dealer(SID,OWNER,HALL,digest("terms"),20,5,
                side(Network.FCH,2,1,546,1_000_000,9_000_000),null,side(Network.DOGE,6,2000,1_000_001,2000*DOGE,5000*DOGE))));
    }
    static Window quiet(Head at) { return new Window(at,at,List.of()); }

    @Test void aPaymentUpToThePublishedStartIsTheOwnersFundingAndTheNextOneASwap() throws Exception {
        Config was=config(new Head(50,digest("doge start")));
        Dealer d=was.dealers().get(0);
        java.util.function.BiFunction<Side,Long,Side> at=(x,h)->new Side(x.dealer(),x.vault(),x.recovery(),x.openingDealer(),x.openingVault(),
                x.openingRecovery(),x.confirmations(),x.feeRate(),x.minOutput(),x.exposureBps(),null,h);
        Config config=new Config(was.hallId(),was.allowedOwners(),was.start(),List.of(new Dealer(d.sid(),d.owner(),d.swapHallId(),d.revision(),
                d.swapBps(),d.hallBps(),at.apply(d.fch(),FCH_START.height()+1),null,at.apply(d.doge(),50L))));
        try (var db=new Ledger(dir.resolve("start.db"),config,true)) {
            Head f1=new Head(FCH_START.height()+1,digest("s1")), f2=new Head(f1.height()+1,digest("s2")), d1=new Head(51,digest("d1"));
            long before=db.listings().get(0).fch().dealer();
            var fch=new Window(FCH_START,f2,List.of(
                    new Frame(f1,FCH_START.hash(),1000,List.of(new Movement(digest("funding"),1,List.of(),List.of(new Leg(0,fid(DEALER),700_000))))),
                    new Frame(f2,f1.hash(),1060,List.of(new Movement(digest("swap"),1,List.of(),List.of(new Leg(0,fid(DEALER),800_000)))))));
            db.commit(db.status().tips(),fch,new Window(was.start().doge(),d1,List.of(new Frame(d1,was.start().doge().hash(),1000,List.of()))));
            assertEquals(Kind.DONATION,db.payments(Network.FCH,digest("funding")).get(0).event().kind());
            assertEquals(Kind.PAYMENT,db.payments(Network.FCH,digest("swap")).get(0).event().kind());
            assertEquals(before+1_500_000,db.listings().get(0).fch().dealer(),"both count in the reserve");
        }
    }

    @Test void theLedgerHoldsAnFchDogePairAndNamesOnlyItsChains() throws Exception {
        Chain c=chain();
        Head start=c.tip();
        String deposit=pay(1,new Coin(id(funding()),0),new Out(500*DOGE,lock(DEALER)),new Out(399*DOGE,lock(CUSTOMER)));
        c.add(deposit);
        for (int i=0;i<5;i++) c.add();
        Config config=config(start);
        try (var one=new Operator(c);var two=new Operator(c);var a=one.open();var b=two.open();
             var db=new Ledger(dir.resolve("doge.db"),config,true)) {
            // An FCH payment that becomes eligible in the same second goes first.
            long same=c.blocks.get(start.height()+6).time();
            Head f1=new Head(51,digest("f1")), f2=new Head(52,digest("f2"));
            String fchPay=digest("fch payment");
            var fch=new Window(FCH_START,f2,List.of(new Frame(f1,FCH_START.hash(),same-60,List.of(new Movement(fchPay,1,List.of(),
                    List.of(new Leg(0,fid(DEALER),700_000))))),new Frame(f2,f1.hash(),same,List.of())));
            db.commit(db.status().tips(),fch,new DogeHistory(a,b,start.height()+6).read(start,WATCHES));
            var page=db.page(SID,0,10,true);
            assertEquals(List.of(Network.FCH,Network.DOGE),page.entries().stream().map(e->e.event().network()).toList());
            Event e=page.entries().get(1).event();
            assertEquals(SID+"|DOGE|"+id(deposit)+"|0",e.id());
            assertEquals(start.height()+6,e.eligibleHeight());
            assertEquals(534_000,e.refundFee(),"267 bytes at 2,000 units");
            var listing=db.listings().get(0);
            assertEquals(7500*DOGE,listing.doge().publicReserve());
            assertNull(listing.bch());
            String json=JSON.toJson(db.status())+JSON.toJson(listing);
            assertTrue(json.contains("\"doge\"") && !json.contains("\"bch\""),json);
            assertEquals("OBSERVED",db.payments(Network.DOGE,id(deposit)).get(0).status());
            assertThrows(IllegalArgumentException.class,()->db.payments(Network.BCH,id(deposit)));

            // Two blocks without a payment are replaced: followed. The deposit's own block: never.
            Head old=c.tip();
            assertThrows(Fork.class,()->db.rollback(Network.DOGE,List.of(new Head(old.height(),digest("x")))));
            assertEquals(Coverage.COMPLETE,db.status().coverage());
        }
        // The same file opens again, and never for another pair or start.
        try (var db=new Ledger(dir.resolve("doge.db"),config,true)) { assertEquals(Network.DOGE,db.status().tips().quote()); }
        assertThrows(IllegalArgumentException.class,()->new Ledger(dir.resolve("doge.db"),config(new Head(7,digest("s"))),true));
    }

    @Test void anFchBchConfigurationIsWrittenAsBefore() {
        String json=JSON.toJson(RelayTest.config(RelayTest.PILOT));
        assertFalse(json.contains("doge") || json.contains("null"),json);
        assertTrue(json.contains("\"start\":{\"fch\":{") && json.contains("},\"bch\":{"));
        Side f=side(Network.FCH,2,1,546,1,1), d=side(Network.DOGE,6,1,546,1,1);
        assertThrows(IllegalArgumentException.class,()->new Dealer(SID,OWNER,HALL,digest("t"),20,5,f,d,d));
        assertThrows(IllegalArgumentException.class,()->new Dealer(SID,OWNER,HALL,digest("t"),20,5,f,null,null));
        assertThrows(IllegalArgumentException.class,()->new Tips(FCH_START,null,null));
        // A dealer of one pair in the other pair's configuration.
        var bch=RelayTest.config(RelayTest.PILOT);
        assertThrows(IllegalArgumentException.class,()->new Config(bch.hallId(),bch.allowedOwners(),Tips.of(FCH_START,Network.DOGE,FCH_START),bch.dealers()));
    }

    static String reference(Event order,String action) { return referenceScript(order.marker(action)); }
    static Event order(Network n,String txid) {
        return new Event(SID+"|"+n+"|"+txid+"|0",SID,n,txid,0,500*DOGE,new Head(9,digest("b")),1,1,10,Kind.PAYMENT,digest("terms"),534_000);
    }

    @Test void relaysDogeSettlementsInTheirOwnSignatureFormOnly() {
        Config c=config(new Head(9,digest("start")));
        Event paid=order(Network.FCH,digest("fch deposit"));
        Coin coin=new Coin(digest("dealer coin"),0);
        Out customer=new Out(100*DOGE,lock(CUSTOMER)), ref=new Out(0,reference(paid,"pay")), change=new Out(50*DOGE,lock(DEALER));
        String payout=tx(DEALER,2,1,List.of(coin),customer,change,ref);
        var checked=Relay.check(c,paid,new Relay.Request(Network.DOGE,paid.id(),Relay.Action.PAY,payout));
        assertEquals(id(payout),checked.txid());
        assertEquals(100*DOGE,checked.amount());
        assertEquals(301,10+Network.DOGE.inputBytes()+68+75);

        record Bad(String why,Network n,String raw) {}
        for (Bad b:List.of(new Bad("fork ID on DOGE",Network.DOGE,tx(DEALER,2,0x41,List.of(coin),customer,change,ref)),
                new Bad("another chain",Network.BCH,payout),new Bad("another key",Network.DOGE,tx(CUSTOMER,2,1,List.of(coin),customer,change,ref)),
                new Bad("below DOGE's minimum",Network.DOGE,tx(DEALER,2,1,List.of(coin),new Out(1_000_000,lock(CUSTOMER)),change,ref)),
                new Bad("to the vault",Network.DOGE,tx(DEALER,2,1,List.of(coin),new Out(DOGE,lock(VAULT)),change,ref))))
            assertThrows(IllegalArgumentException.class,()->Relay.check(c,paid,new Relay.Request(b.n(),paid.id(),Relay.Action.PAY,b.raw())),b.why());

        // A DOGE deposit: refunded on DOGE, paid on FCH with FCH's own form.
        Event in=order(Network.DOGE,digest("doge deposit"));
        String refund=tx(DEALER,2,1,List.of(new Coin(in.txid(),0)),new Out(499*DOGE,lock(CUSTOMER)),new Out(0,reference(in,"refund")));
        assertEquals(499*DOGE,Relay.check(c,in,new Relay.Request(Network.DOGE,in.id(),Relay.Action.REFUND,refund)).amount());
        String fch=tx(DEALER,2,0x41,List.of(coin),new Out(90_000,lock(CUSTOMER)),new Out(0,reference(in,"pay")));
        assertEquals(90_000,Relay.check(c,in,new Relay.Request(Network.FCH,in.id(),Relay.Action.PAY,fch)).amount());
        assertThrows(IllegalArgumentException.class,()->Relay.check(c,in,new Relay.Request(Network.FCH,in.id(),Relay.Action.PAY,
                tx(DEALER,2,1,List.of(coin),new Out(90_000,lock(CUSTOMER)),new Out(0,reference(in,"pay"))))),"no fork ID on FCH");
    }

    @Test void aPaymentMinedUnderAnotherIdIsSettledUnderItsFirstOne() throws Exception {
        Coin coin=new Coin(id(funding()),0);
        Out[] outs={new Out(500*DOGE,lock(DEALER)),new Out(399*DOGE,lock(CUSTOMER))};
        String first=pay(1,coin,outs), mined=pay(7,coin,outs);
        assertNotEquals(id(first),id(mined));
        assertEquals(RawTx.print(HEX.parseHex(first)),RawTx.print(HEX.parseHex(mined)));
        assertNotEquals(RawTx.print(HEX.parseHex(first)),RawTx.print(HEX.parseHex(pay(1,coin,new Out(501*DOGE,lock(DEALER)),new Out(398*DOGE,lock(CUSTOMER))))));
        Chain c=chain();
        Head start=c.tip();
        c.add(mined);
        for (int i=0;i<5;i++) c.add();
        Config config=config(start);
        var sent=new ArrayList<String>();
        var serving=new Monitor.Health("WATCH",false,true,true,"CURRENT",null,null,Map.of());
        try (var one=new Operator(c);var two=new Operator(c);var a=one.open();var b=two.open();
             var db=new Ledger(dir.resolve("db"),config,true);
             var http=new HallHttp(db,0,Map.of(),Clock.systemUTC(),()->serving)) {
            db.commit(db.status().tips(),quiet(FCH_START),new DogeHistory(a,b,start.height()+6).read(start,WATCHES));
            http.enableRelay((n,raw)->{ sent.add(raw); return id(raw); },dir.resolve("relays.jsonl"));
            Event named=order(Network.DOGE,id(first));
            String payout=tx(DEALER,2,0x41,List.of(new Coin(digest("fch coin"),0)),new Out(90_000,lock(CUSTOMER)),new Out(0,reference(named,"pay")));
            // Without the first bytes the hall knows no such order; with others' bytes it refuses.
            assertEquals(404,deliver(http,named.id(),payout,null).code());
            assertEquals(422,deliver(http,named.id(),payout,mined).code());
            String unrelated=pay(1,coin,new Out(1,lock(DEALER)));
            assertEquals(404,deliver(http,order(Network.DOGE,id(unrelated)).id(),payout,unrelated).code());
            assertTrue(sent.isEmpty());
            var ok=deliver(http,named.id(),payout,first);
            assertEquals(200,ok.code(),JSON.toJson(ok.body()));
            assertEquals(List.of(payout),sent);
            // The reference must still be the one of the ID it is delivered under.
            assertEquals(422,deliver(http,SID+"|DOGE|"+id(mined)+"|0",payout,null).code());
            assertThrows(IllegalArgumentException.class,()->db.renamedOrder(SID,SID+"|FCH|"+id(first)+"|0",HEX.parseHex(first)));
        }
    }
    static HallHttp.Response deliver(HallHttp http,String order,String raw,String deposit) throws Exception {
        var j=new JsonObject();
        j.addProperty("network","FCH"); j.addProperty("order",order); j.addProperty("action","pay"); j.addProperty("rawTx",raw);
        if (deposit!=null) j.addProperty("deposit",deposit);
        return http.deliverFrom(SID,j.toString().getBytes(StandardCharsets.UTF_8));
    }

    @Test void broadcastsThroughEitherOperatorAndKnowsARepeat() throws Exception {
        Chain c=chain(), other=chain();
        String raw=tx(DEALER,2,1,List.of(new Coin(id(funding()),1)),new Out(DOGE,lock(CUSTOMER)));
        try (var one=new Operator(c);var two=new Operator(other)) {
            one.down=true;
            try (var a=one.open();var b=two.open()) { assertEquals(id(raw),DogeHistory.broadcast(List.of(a,b),raw)); }
            assertEquals(List.of(raw),two.sent);
            // The answer was lost: the same bytes again count as relayed, and nothing new is sent.
            try (var a=one.open();var b=two.open()) { assertEquals(id(raw),DogeHistory.broadcast(List.of(a,b),raw)); }
            assertEquals(1,two.sent.size());
            two.down=true;
            try (var a=one.open();var b=two.open()) { assertThrows(IOException.class,()->DogeHistory.broadcast(List.of(a,b),raw)); }
        }
    }

    @Test void theMonitorFollowsAShortDogeReorganization() throws Exception {
        Chain c=chain();
        Head start=c.tip();
        for (int i=0;i<4;i++) c.add();
        long[] now={2_000_000_000L};
        var clock=new Clock() {
            public Instant instant() { return Instant.ofEpochSecond(now[0]); }
            public ZoneId getZone(){ return ZoneOffset.UTC; }
            public Clock withZone(ZoneId z){ return this; }
        };
        var pool=Executors.newFixedThreadPool(4);
        try (var one=new Operator(c);var two=new Operator(c);
             var db=new Ledger(dir.resolve("w.db"),config(start),true);var s=new MonitorStore(dir.resolve("s.db"),"t");
             var m=new Monitor(new Monitor.Settings(Monitor.Mode.WATCH,60,8787),s,db,clock)) {
            var sources=new Monitor.Fetch() {
                public MonitorSources.Chain read(Network n,Head after,Set<String> w,Trace t) throws Exception {
                    if (n==Network.FCH) return new MonitorSources.Chain(after,quiet(after));
                    assertEquals(Network.DOGE,n);
                    try (var a=one.open();var b=two.open()) { return MonitorSources.doge(pool,after,w,t,List.of("a","b"),a,b); }
                }
                public List<Head> heads(Network n,long from,long to) throws Exception {
                    assertEquals(Network.DOGE,n);
                    try (var a=one.open();var b=two.open()) { return agreed(DogeHistory.heads(a,from,to),DogeHistory.heads(b,from,to)); }
                }
            };
            var first=m.poll(sources);
            assertEquals("CURRENT",first.state());
            assertTrue(first.latest().has("doge") && !first.latest().has("bch"));
            assertTrue(s.usage().containsKey("a"));
            c.drop(start.height()+3);
            for (int i=0;i<3;i++) c.fork("new branch");
            now[0]+=200;
            assertEquals("PAUSED",m.poll(sources).state());
            assertEquals(start.height()+2,db.status().tips().doge().height());
            now[0]+=300;
            assertEquals("CURRENT",m.poll(sources).state());
            assertEquals(c.tip(),db.status().tips().doge());
        } finally { pool.shutdownNow(); }
    }

    @Test void theOlderTokenNamesItsDealerOnceASecondOneIsServed() {
        Config one=config(new Head(1,digest("one"))), two=JSON.fromJson(JSON.toJson(one).replace(SID,digest("another")),Config.class);
        assertEquals(Map.of(),Monitor.tokens(List.of(one,two),null,null));
        assertEquals(Map.of(SID,"t"),Monitor.tokens(List.of(one),"t",null));
        assertThrows(IllegalArgumentException.class,()->Monitor.tokens(List.of(one,two),"t",null));
        assertEquals(Map.of(SID,"t"),Monitor.tokens(List.of(one,two),"t",SID));
        assertThrows(IllegalArgumentException.class,()->Monitor.tokens(List.of(one,two),"t",digest("unknown")));
    }

    @Test void oneHallServesBothPairsUnderOneKey() throws Exception {
        Config bch=RelayTest.config(RelayTest.PILOT), own=config(new Head(9,digest("start")));
        Config dogePair=new Config(bch.hallId(),own.allowedOwners(),own.start(),List.of(new Dealer(SID,OWNER,bch.hallId(),digest("terms"),20,5,
                own.dealers().get(0).fch(),null,own.dealers().get(0).doge())));
        var calls=new ArrayList<String>();
        try (var a=new Ledger(dir.resolve("a.db"),bch);var b=new Ledger(dir.resolve("b.db"),dogePair);
             var ra=new HallHttp(a,0,Map.of());var rb=new HallHttp(b,0,Map.of())) {
            var c=new SwapComponent(List.of(new SwapComponent.Pair(bch,ra,(sid,x)->{ calls.add("bch "+sid); return new HallHttp.Response(200,Map.of()); },()->true),
                    new SwapComponent.Pair(dogePair,rb,(sid,x)->{ calls.add("doge "+sid); return new HallHttp.Response(200,Map.of()); },()->false)),System::currentTimeMillis);
            String pairs=ask(c,"swap_hall.pairs",Map.of(),"x");
            assertTrue(pairs.contains("FCH/BCH") && pairs.contains("FCH/DOGE"),pairs);
            // Without a pair the calls answer as in FBSP2V4.
            assertTrue(ask(c,"swap_hall.dealers",Map.of(),"x").contains(RelayTest.PILOT));
            assertTrue(ask(c,"swap_hall.dealers",Map.of("pair","FCH/DOGE"),"x").contains(SID));
            assertTrue(ask(c,"swap_hall.health",Map.of("pair","FCH/DOGE"),"x").contains("\"doge\""));
            assertTrue(ask(c,"swap_hall.history",Map.of("sid",SID),"x").contains(SID));
            assertTrue(ask(c,"swap_hall.payment",Map.of("network","DOGE","txid","ab".repeat(32)),"x").contains("\"doge\""));
            assertTrue(ask(c,"swap_hall.payment",Map.of("network","FCH","txid","ab".repeat(32)),"x").contains("\"bch\""));
            assertTrue(ask(c,"swap_hall.payment",Map.of("network","FCH","txid","ab".repeat(32),"pair","FCH/DOGE"),"x").contains("\"doge\""));
            for (Map<String,?> bad:List.of(Map.of("pair","FCH/LTC"),Map.of("pair","BCH/DOGE")))
                assertEquals(FapiCode.BAD_REQUEST,c.handleRequest(FapiRequest.operation("swap_hall.dealers",bad),"x").getCode());
            assertEquals(FapiCode.BAD_REQUEST,c.handleRequest(FapiRequest.operation("swap_hall.payment",
                    Map.of("network","DOGE","txid","ab".repeat(32),"pair","FCH/BCH")),"x").getCode());
            // Each dealer's key leads to its own pair.
            String status=ask(c,"swap_hall.status",Map.of(),fid(DEALER));
            assertTrue(status.contains(SID) && status.contains("FCH/DOGE") && status.contains("\"serving\":false"),status);
            ask(c,"swap_hall.deliver",Map.of(),fid(DEALER));
            ask(c,"swap_hall.deliver",Map.of(),bch.dealers().get(0).fch().dealer());
            assertEquals(List.of("doge "+SID,"bch "+RelayTest.PILOT),calls);
        }
        Files.writeString(dir.resolve("hall.json"),JSON.toJson(bch));
        assertEquals(Set.of(""),Monitor.readPairs(dir).keySet());
        Files.writeString(dir.resolve("hall-doge.json"),JSON.toJson(dogePair));
        assertEquals(List.of("FCH/BCH","FCH/DOGE"),Monitor.readPairs(dir).values().stream().map(Config::pair).toList());
        // Another hall's file, or the wrong pair under this name.
        Files.writeString(dir.resolve("hall-doge.json"),JSON.toJson(own));
        assertThrows(IllegalArgumentException.class,()->Monitor.readPairs(dir));
        Files.writeString(dir.resolve("hall-doge.json"),JSON.toJson(bch));
        assertThrows(IllegalArgumentException.class,()->Monitor.readPairs(dir));
    }
    static String ask(SwapComponent c,String call,Map<String,?> params,String peer) {
        var r=c.handleRequest(FapiRequest.operation(call,params),peer);
        assertEquals(FapiCode.SUCCESS,r.getCode(),call+" "+params+" "+r.getMessage());
        return JSON.toJson(r.getData());
    }

    @Test void setupReadsADogeBalanceAndPinsThePublishedRules() throws Exception {
        Chain c=chain();
        try (var one=new Operator(c);var two=new Operator(c);var a=one.open();var b=two.open()) {
            assertEquals(5000*DOGE,Setup.dogeBalance(a,b,doge(VAULT),FIRST+1));
            assertEquals(0,Setup.dogeBalance(a,b,doge(VAULT),FIRST));
            two.hidden.add(id(funding()));
            assertThrows(IllegalArgumentException.class,()->Setup.dogeBalance(a,b,doge(VAULT),FIRST+1));
        }
        for (var e:Map.of(Network.BCH,"FBSP1V3_SwapDealer.md",Network.DOGE,"FBSP1V5_SwapDealer.md").entrySet()) {
            var sha=java.security.MessageDigest.getInstance("SHA-256");
            byte[] file=java.nio.file.Files.readAllBytes(java.nio.file.Path.of("protocols",e.getValue()));
            assertEquals(HexFormat.of().formatHex(sha.digest(sha.digest(file))),Setup.dealerDid(e.getKey()),"the document in this repository");
        }
        assertEquals(DogeHistory.DEFAULT,DogeHistory.operators(null));
        var own=DogeHistory.operators("a.example:1,b.example:2;c.example:3");
        assertEquals(List.of(List.of("a.example:1","b.example:2"),List.of("c.example:3")),own.stream().map(DogeHistory.Operator::servers).toList());
        for (String bad:List.of("a:1","a:1;a:1",";b:1","a:1;a:2","a:1;b:1;c:1;d:1;e:1"))
            assertThrows(IllegalArgumentException.class,()->DogeHistory.operators(bad),bad);
        assertEquals(3,DogeHistory.operators("a:1;b:1;c:1#"+"ab".repeat(32)).size());
        assertThrows(IllegalArgumentException.class,()->DogeHistory.hash160(fid(DEALER)));
    }

    static long count(Operator o,String method) { return o.asked.stream().filter(method::equals).count(); }
    static DogeSources sources(Map<String,Operator> by) {
        return new DogeSources(by.keySet().stream().map(n->new DogeHistory.Operator(n,List.of("x:1"))).toList(),o->by.get(o.name()).open());
    }
    static Map<String,Operator> three(Operator a,Operator b,Operator c) {
        var m=new LinkedHashMap<String,Operator>(); m.put("a",a); m.put("b",b); m.put("c",c); return m;
    }

    @Test void aConnectionIsKeptAndAQuietRoundAsksLittle() throws Exception {
        Chain c=chain();
        var pool=Executors.newFixedThreadPool(2);
        try (var one=new Operator(c);var two=new Operator(c);var three=new Operator(c);var s=sources(three(one,two,three))) {
            Head at=s.read(pool,c.tip(),WATCHES,new Trace(),1000).common();
            assertEquals(List.of("server.version","blockchain.block.header","blockchain.headers.subscribe"),one.asked);
            one.asked.clear(); two.asked.clear();
            s.read(pool,at,WATCHES,new Trace(),1180);
            assertEquals(List.of("blockchain.headers.subscribe"),one.asked,"nothing new: one question");
            one.asked.clear();
            for (int i=0;i<3;i++) c.add();
            var trace=new Trace();
            at=s.read(pool,at,WATCHES,trace,1360).window().tip();
            assertEquals(c.tip(),at);
            // The recovery address has no transaction; the other two histories are read once.
            String hash="blockchain.scripthash.subscribe", rows="blockchain.scripthash.get_history";
            assertEquals(List.of("blockchain.headers.subscribe","blockchain.block.headers"),one.asked.subList(0,2));
            assertEquals(List.of(3L,2L),List.of(count(one,hash),count(one,rows)));
            assertEquals(7,trace.samples.get(0).requests(),"each round counts its own requests");
            one.asked.clear();
            c.add();
            at=s.read(pool,at,WATCHES,new Trace(),1400).window().tip();
            assertEquals(List.of(3L,0L),List.of(count(one,hash),count(one,rows)),"no hash changed");
            one.asked.clear();
            // A payment changes one hash: that history is read again, and the payment found.
            String deposit=pay(1,new Coin(id(funding()),0),new Out(500*DOGE,lock(DEALER)),new Out(399*DOGE,lock(CUSTOMER)));
            c.add(deposit);
            var paid=s.read(pool,at,WATCHES,new Trace(),1420).window();
            at=paid.tip();
            assertEquals(id(deposit),paid.frames().get(0).transactions().get(0).txid());
            assertEquals(List.of(3L,1L),List.of(count(one,hash),count(one,rows)));
            // A history that doesn't give the server's hash is used, but never kept.
            one.wrongHash=two.wrongHash=true;
            for (int i=0;i<2;i++) {
                one.asked.clear();
                c.add();
                at=s.read(pool,at,WATCHES,new Trace(),1440+i).window().tip();
                assertEquals(2L,count(one,rows));
            }
            one.wrongHash=two.wrongHash=false;
            // The server closed the idle connection: opened again within the round, and no failure.
            one.hangUp();
            c.add();
            assertEquals(c.tip(),s.read(pool,at,WATCHES,new Trace(),1540).window().tip());
            assertEquals(List.of("a","b"),s.pair(1540).stream().map(DogeHistory.Operator::name).toList());
            assertTrue(three.asked.isEmpty(),"the backup is not asked while the two work");
        } finally { pool.shutdownNow(); }
    }

    @Test void theBackupTakesAFailedOrStuckOperatorsPlaceButSettlesNoDisagreement() throws Exception {
        Chain c=chain(), old=chain();
        Head after=c.tip();
        for (int i=0;i<4;i++) c.add();
        String deposit=pay(1,new Coin(id(funding()),0),new Out(500*DOGE,lock(DEALER)),new Out(399*DOGE,lock(CUSTOMER)));
        c.add(deposit);
        var pool=Executors.newFixedThreadPool(2);
        java.util.function.Function<List<DogeHistory.Operator>,String> names=l->l.get(0).name()+l.get(1).name();
        try (var one=new Operator(c);var two=new Operator(c);var three=new Operator(c);var stuck=new Operator(old)) {
            try (var s=sources(three(one,two,three))) {
                two.refuses=true;
                assertThrows(Exception.class,()->s.read(pool,after,WATCHES,new Trace(),1000));
                assertEquals("ac",names.apply(s.pair(1001)));
                assertEquals(c.tip(),s.read(pool,after,WATCHES,new Trace(),1120).window().tip());
                assertEquals("ab",names.apply(s.pair(1000+DogeSources.REST)),"tried again after its rest");
                assertThrows(Exception.class,()->s.read(pool,after,WATCHES,new Trace(),1600));
                assertEquals("ac",names.apply(s.pair(1600+2*DogeSources.REST-1)),"then it rests twice as long");
                two.refuses=false;
                assertEquals(c.tip(),s.read(pool,after,WATCHES,new Trace(),3000).window().tip());
                assertEquals("ab",names.apply(s.pair(3001)));
                // One of two working operators leaves a payment out.
                two.hidden.add(id(deposit));
                assertThrows(IllegalArgumentException.class,()->s.read(pool,after,WATCHES,new Trace(),3200));
                assertEquals("ab",names.apply(s.pair(3201)));
                assertEquals(0,three.asked.stream().filter("blockchain.transaction.broadcast"::equals).count());
            }
            try (var s=sources(three(one,stuck,three))) {
                assertThrows(Lag.class,()->s.read(pool,after,WATCHES,new Trace(),1000));
                assertEquals("ac",names.apply(s.pair(1001)));
            }
            // Both out at once is more likely our own connection: nobody rests.
            one.down=two.down=true;
            try (var s=sources(three(one,two,three))) {
                assertThrows(Exception.class,()->s.read(pool,after,WATCHES,new Trace(),1000));
                assertEquals("ab",names.apply(s.pair(1001)));
            }
        } finally { pool.shutdownNow(); }
    }

    @Test void aMonitorReadsDogeEveryThreeMinutesThroughItsOwnSources() throws Exception {
        Chain c=chain();
        Head start=c.tip();
        long[] time={86_400*100};
        Clock clock=new Clock() {
            public ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(ZoneId z) { return this; }
            public Instant instant() { return Instant.ofEpochSecond(time[0]); }
        };
        List<Long> reads=new ArrayList<>();
        try (var one=new Operator(c);var two=new Operator(c);var db=new Ledger(dir.resolve("m.db"),config(start),true);
             var store=new MonitorStore(dir.resolve("m-metrics.db"),"t");
             var m=new Monitor(new Monitor.Settings(Monitor.Mode.WATCH,60,120,8787),store,db,clock)) {
            var by=new LinkedHashMap<String,Operator>(); by.put("a",one); by.put("b",two);
            m.dogeOpener=()->sources(by);
            Monitor.Fetch f=(n,anchor,watches,t)->{
                if (n==Network.FCH) return new MonitorSources.Chain(anchor,quiet(anchor));
                reads.add(time[0]-86_400*100);
                return m.live.read(n,anchor,watches,t);
            };
            assertTimeoutPreemptively(Duration.ofSeconds(20),()->{
                for (int i=0;i<7;i++) { assertEquals("CURRENT",m.poll(f).state()); c.add(); time[0]+=60; }
            });
            assertEquals(List.of(0L,180L,360L),reads);
            assertEquals(c.tip().height()-1,db.status().tips().doge().height());
            long total=store.usage().get("a").requests();
            assertEquals(3+7+5,total);
            assertEquals(total,store.usage().get("a").today());
            time[0]+=86_400;
            m.poll(f);
            assertTrue(store.usage().get("a").today()<=7 && store.usage().get("a").requests()>total,"a new day counts from nothing");
        }
    }

    @Test void onlyTheNamedCertificateIsAcceptedForAPinnedServer() throws Exception {
        String[] hash=new String[2];
        var ctx=new javax.net.ssl.SSLContext[2];
        for (int i=0;i<2;i++) {
            Path f=dir.resolve(i+".p12");
            // The second one has expired.
            Process k=new ProcessBuilder(System.getProperty("java.home")+"/bin/keytool","-genkeypair","-alias","a","-keyalg","RSA","-dname","CN=other.test",
                    "-startdate",i==0?"-1d":"-10d","-validity","5","-storetype","PKCS12","-storepass","secret","-keystore",f.toString()).redirectErrorStream(true).start();
            k.getInputStream().readAllBytes();
            assertEquals(0,k.waitFor());
            var ks=java.security.KeyStore.getInstance("PKCS12");
            try (var in=Files.newInputStream(f)) { ks.load(in,"secret".toCharArray()); }
            hash[i]=HEX.formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(ks.getCertificate("a").getEncoded()));
            var km=javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm());
            km.init(ks,"secret".toCharArray());
            ctx[i]=javax.net.ssl.SSLContext.getInstance("TLS");
            ctx[i].init(km.getKeyManagers(),null,null);
        }
        assertTrue(dials(ctx[0],hash[0]));
        assertFalse(dials(ctx[0],hash[1]),"another certificate");
        assertFalse(dials(ctx[1],hash[1]),"expired");
        assertFalse(dials(ctx[0],null),"self-signed without a pin");
        assertThrows(IllegalArgumentException.class,()->new BchElectrum(List.of("a.example:1#c369"),BchElectrum.TLS,5));
    }
    private static boolean dials(javax.net.ssl.SSLContext c,String pin) throws Exception {
        try (var server=c.getServerSocketFactory().createServerSocket(0,1,InetAddress.getLoopbackAddress())) {
            var t=new Thread(()->{ try (Socket s=server.accept()) { s.getInputStream().read(); } catch (IOException ignored) {} });
            t.start();
            try (Socket s=pin==null?BchElectrum.TLS.open("localhost",server.getLocalPort()):BchElectrum.TLS.pinned("localhost",server.getLocalPort(),pin)) { return true; }
            catch (javax.net.ssl.SSLException e) { return false; }
            finally { t.join(5000); }
        }
    }

    /** DOGE blocks 6519807 and 6519808, as an operator sent them: the first one's proof has SegWit's layout. */
    @Test void aMergeMiningProofWithWitnessesIsRead() throws Exception {
        String one="04016200844e8a303bc1aeb4313c8bdb84836a040878080552d7ec4061de98b8a2351344955da317a7c64acae5d89e81d210cb1422f48112b52255c6"+
                "7dd49c3bdea5134d5cc9346b9ee85a1900000000020000000001010000000000000000000000000000000000000000000000000000000000000000ff"+
                "ffffff4c03dd6b31045ec9346b08656d63645f5233302cfabe6d6dbefd617b192ddd588d8d170cf9a3e749cb594837d7ecceb05d3b6545aecdce2820"+
                "000000000000000c013b6b4000004ed561030000000000000295c0412500000000160014a0210a92fdaef52ea18f0c8fdb9246a751617b5200000000"+
                "00000000266a24aa21a9edc2b869413972957afd5085769c4f146f95b36a104c6d5d0433109197e20d95800120000000000000000000000000000000"+
                "000000000000000000000000000000000000000000a8389470dcd07a0d3fd49ce0881a4504c89309e0c2bae3c854be8e117732921b0660bf4222d8c7"+
                "cfe015aea7bfc91fcade883370c856d2ec338f6b25ad8e004fe64775a4ec131f63be3e81db061b9bd7711e78e8510fb03c6558697a119774ec0b2dd6"+
                "6e0099691a74e41b9d1f41d3b430ee98ce4e07f01f8530e54c8b9cab106814c4f79dc49a08d757cf0a1213805cbdada880c45694bdc4411f4427bb9d"+
                "5a2e1bcf69e4b78d787a55f390d0f7c21f054cc18517065639a78818d7a9c71b0240674e07c76774a6e00dfaaba2f651ebd33cdfe3f381bc3e41daad"+
                "2f889408121d00000000050000000000000000000000000000000000000000000000000000000000000000e2f61c3f71d1defd3fa999dfa36953755c"+
                "690689799962b48bebd836974e8cf97d24db2bfa41474bfb2f877d688fac5faa5e10a2808cf9de307370b93352e54859c9021230568622fd92aaaedd"+
                "a1bd722af93c61d2f3863462a8e0ee9943f16a63dcdf63860fac38a34f08f2f59a4dbaf857e22d1c4cd43a968a7064aa0064a5180000000000002078"+
                "0dd4bfef70d002960844a669f025e1cfa3d555b930056159080aca32dffdc705e417fe0cc9120f7cda352175f957c36e0a0aa876363d11c92259176c"+
                "db90173dc9346b9658381914c41bc6";
        String two="04016200762bb90ce68f7cd3d6766b11c3032d29f4cb4c9b253d72804c527d74cef49442e44f2d025aad296bb15ed7f0fc3ccadfc755c1b46bbdf0e4"+
                "ae43deef495219e361c9346b007c62190000000001000000010000000000000000000000000000000000000000000000000000000000000000ffffff"+
                "ff5203dd6b31194d696e656420627920416e74506f6f6cb90159036c52c1bd01fabe6d6d0aad52b4f938ffc490ce2ef81693056e1669cf18e5074523"+
                "4659d208f4ddaa032000000000000000000059e020000000ffffffff039cbc4f25000000001976a914bc14b37375146785074671bbaf5804133e5827"+
                "e588ac0000000000000000266a24aa21a9ed8cada88d57ddad2b0b10fdda9e5456db0719f0e6dd33aa734978a07ab98b1d710000000000000000146a"+
                "12455853415401000d130f0e0e0b041f12001300000000b67295c713352ca81214f5550346f9065a739b117c08ebf25f00000000000000087471d721"+
                "3b490bad169418fe66cacb1d167305be40a380414adacd7ad893111ea2d3fbe07ad3bcc4dbd768644de0a18fc658b5a73dd465f1e436b176dbbdcc2c"+
                "4625e0531cc9272fc798ac3a2e94e31699fa7ce37a3079fd7adda3dbef9ed02811b17d7c7a2e10a9b89eb2323ae122dd4d567a9fe0022792b9199ec8"+
                "ae9a77c8a08bec9bff6f80de772252a985ad047116621e06359e3f45b71a09f1032db763382b4edd3c75859c8dfc5182d30d6144f6c5cd4bd0fbbbc9"+
                "0a30e161fd1a4070453798111ff36ffb7b5641940288be5024cadb962277a7b2a0f3781602c1a1c324a6bff2a5c37599ed0cf213d3c16331593815d3"+
                "c72e9b68da569c5f8d867f55000000000519000000000000000000000000000000000000000000000000000000000000009673f696e5825601a920ad"+
                "8c0059c7c80893bcb6d0234f8011426f7bc33ab6e729dc6f732473e373bb8a2f93ca08e112bb1e30f398c2c67ee6208ce643524afd1c32256bae4327"+
                "a385fc8ab6629603d8e42e9262e1f868afeb7cf146d685740cf2f39e08bef191be2ed442e91edc5118013ff65a944d05685b67961fd83891d2180000"+
                "0000000020780dd4bfef70d002960844a669f025e1cfa3d555b930056159080aca32dffdc70e174ea9b4719c261af03a7a735852c1164ef1b32344c6"+
                "a1267b72dee499e321bcc9346b965838194011fbd6";
        byte[] both=HexFormat.of().parseHex(one+two);
        assertEquals(List.of(one.substring(0,160),two.substring(0,160)),RawTx.headers(both,2));
        var first=BlockProof.rawHeader(one.substring(0,160));
        assertEquals("4294f4ce747d524c80723d259b4ccbf4292d03c3116b76d6d37c8fe60cb92b76",first.hash());
        assertEquals(first.hash(),BlockProof.rawHeader(two.substring(0,160)).parent());
        assertThrows(IllegalArgumentException.class,()->RawTx.headers(HexFormat.of().parseHex(one+"00"),1));
    }
}
