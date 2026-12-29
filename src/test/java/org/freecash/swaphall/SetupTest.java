package org.freecash.swaphall;

import com.google.gson.*;
import core.crypto.KeyTools;
import data.fchData.Cash;
import data.feipData.Service;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

import static org.freecash.swaphall.BchCheck.*;
import static org.freecash.swaphall.Model.*;
import static org.junit.jupiter.api.Assertions.*;

/** A new hall's configuration: only from records and balances both sources agree on. */
class SetupTest {
    @TempDir Path dir;
    private static final String DEALER="0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798",
            VAULT="02c6047f9441ed7d6d3045406e95c07cd85c778e4b8cef3ca7abac09b95c709ee5",
            RECOVERY="02f9308a019258c31049344f85f89d5229b531c845836f99b08601f113bce036f9";
    private static final String HALL=digest("hall"), SID=digest("dealer"), TERMS=digest("terms");
    private static String fid(String pub) { return KeyTools.pubkeyToFchAddr(pub); }

    private static Service dealer() {
        Service s=new Service();
        s.setId(SID); s.setOwner("owner"); s.setDealer(fid(DEALER)); s.setDealerPubkey(DEALER);
        s.setActive(true); s.setClosed(false); s.setLastTxId(TERMS); s.setServices(List.of(HALL));
        s.setType("SWAP_DEALER@No1_NrC7");
        s.setParams(new HashMap<>(Map.of("pair",List.of("FCH","BCH"),"swapHallId",HALL,"protocolDids",List.of(Setup.DEALER_DID),
                "vaultPubkey",VAULT,"recoveryPubkey",RECOVERY,"swapFee","20","hallFee","5","limits",
                Map.of("FCH",RegistrationCheckTest.limits("30","1"),"BCH",RegistrationCheckTest.limits("10","1")))));
        return s;
    }
    private static Service hallService() {
        Service s=new Service();
        s.setId(HALL); s.setOwner("owner"); s.setActive(true); s.setClosed(false); s.setType("FAPI@No1_NrC7");
        s.setComponents(List.of(SwapComponent.TYPE)); s.setDealer(fid(DEALER)); s.setDealerPubkey(DEALER);
        s.setHome(new HashMap<>(Map.of("api","fudp://hall.example.org:8600")));
        return s;
    }

    @Test void theHallKeyIsPrivateNeverReplacedAndMatchesItsPrintedFid() throws Exception {
        Path key=dir.resolve("hall.key");
        var shown=new java.io.ByteArrayOutputStream();
        var out=System.out;
        System.setOut(new java.io.PrintStream(shown));
        try { Setup.newKey(key); } finally { System.setOut(out); }
        assertEquals("rw-------",PosixFilePermissions.toString(Files.getPosixFilePermissions(key)));
        String hex=Files.readString(key).trim();
        assertTrue(shown.toString().contains(Setup.keyFid(key)));
        assertFalse(shown.toString().contains(hex),"the private key is never printed");
        assertThrows(FileAlreadyExistsException.class,()->Setup.newKey(key));
        assertEquals(hex,Files.readString(key).trim());
        assertFalse(Setup.valid(new byte[32]));
    }

    @Test void theHallMustBePublishedAsItWillAnswer() {
        assertEquals(new Setup.Hall(HALL,"owner",fid(DEALER),"fudp://hall.example.org:8600"),Setup.hall(HALL,hallService()));
        List<java.util.function.Consumer<Service>> bad=List.of(s->s.setActive(false),s->s.setClosed(true),
                s->s.setType("SWAP_HALL@No1_NrC7"),s->s.setComponents(List.of("BASE@No1_NrC7")),s->s.setDealerPubkey(VAULT),
                s->s.setHome(new HashMap<>()),s->s.setHome(new HashMap<>(Map.of("api","https://hall.example.org"))),
                s->s.setHome(new HashMap<>(Map.of("api","fudp://hall.example.org"))),s->s.setId(SID));
        for (int i=0;i<bad.size();i++) {
            Service s=hallService();
            bad.get(i).accept(s);
            assertThrows(IllegalArgumentException.class,()->Setup.hall(HALL,s),"case "+i);
        }
        Service other=hallService();
        other.setOwner("another");
        assertThrows(IllegalArgumentException.class,()->Setup.agreed(List.of(hallService(),other),"the hall"));
        assertThrows(IllegalArgumentException.class,()->Setup.agreed(Arrays.asList(hallService(),null),"the hall"));
    }

    @Test void aDealerIsConfiguredFromItsPublicationAndPassesTheMonitorsOwnCheck() throws Exception {
        Map<String,Long> fch=new HashMap<>(), bch=new HashMap<>();
        long n=1;
        for (String pub:List.of(DEALER,VAULT,RECOVERY)) {
            fch.put(fid(pub),n);
            bch.put(RegistrationCheck.address(Network.BCH,fid(pub)),n++*100);
        }
        Dealer d=Setup.dealer(HALL,dealer(),fch,bch);
        assertEquals(new Side(fid(DEALER),fid(VAULT),fid(RECOVERY),1,2,3,30,1,546,2000),d.fch());
        assertEquals(new Side(KeyTools.pubkeyToBchBesh32Addr(DEALER),KeyTools.pubkeyToBchBesh32Addr(VAULT),
                KeyTools.pubkeyToBchBesh32Addr(RECOVERY),100,200,300,10,1,546,2000),d.bch());
        assertEquals(List.of(TERMS,20,5,"owner"),List.of(d.revision(),d.swapBps(),d.hallBps(),d.owner()));
        Config c=new Config(HALL,List.of("owner"),new Tips(new Head(5,digest("f")),new Head(6,digest("b"))),List.of(d));
        Files.writeString(dir.resolve("hall.json"),JSON.toJson(c));
        assertEquals(c,Monitor.readWatch(dir));

        assertThrows(IllegalArgumentException.class,()->Setup.dealer(SID,dealer(),fch,bch),"another hall");
        bch.remove(RegistrationCheck.address(Network.BCH,fid(VAULT)));
        assertThrows(IllegalArgumentException.class,()->Setup.dealer(HALL,dealer(),fch,bch),"a missing balance is never zero");
    }

    private static data.feipData.ServiceHistory revision(String op,long height,Map<String,String> start) {
        var h=new data.feipData.ServiceHistory();
        h.setOp(op); h.setHeight(height); h.setTime(height*60); h.setSigner("owner");
        var p=new HashMap<String,Object>(Map.of("pair",List.of("FCH","BCH"),"protocolDids",List.of(Setup.DEALER_V5_DID)));
        if (start!=null) p.put("start",start);
        h.setParams(p);
        return h;
    }
    private static Map<String,String> at(long fch,long bch) { return Map.of("FCH",""+fch,"BCH",""+bch); }
    private static void check(long tip,data.feipData.ServiceHistory... h) throws Exception {
        Service s=new Service();
        s.setId(SID); s.setParams(h[h.length-1].getParams());
        // Both chains' blocks of one height have the same time.
        Setup.checkStart(s,List.of(h),Network.BCH,tip,(from,to)->java.util.stream.LongStream.rangeClosed(from,to).map(x->x*60).boxed().toList());
    }
    @Test void aStartIsOnlySetInAdvanceAndPostponedBeforeItIsReached() throws Exception {
        check(500,revision("publish",100,null),revision("update",200,null));
        check(500,revision("publish",100,at(150,111)));
        check(500,revision("publish",100,at(150,160)),revision("update",149,at(170,160)),revision("update",300,at(170,160)));
        var rate=revision("rate",400,null);
        rate.setSigner("someone");
        check(500,rate,revision("publish",100,at(150,160)));
        List<data.feipData.ServiceHistory[]> bad=List.of(
                new data.feipData.ServiceHistory[]{revision("publish",100,at(100,160))},
                new data.feipData.ServiceHistory[]{revision("publish",100,at(150,110))},
                new data.feipData.ServiceHistory[]{revision("publish",100,null),revision("update",120,at(150,160))},
                new data.feipData.ServiceHistory[]{revision("publish",100,at(150,160)),revision("update",120,null)},
                new data.feipData.ServiceHistory[]{revision("publish",100,at(150,160)),revision("update",120,at(149,160))},
                new data.feipData.ServiceHistory[]{revision("publish",100,at(150,160)),revision("update",150,at(170,180))},
                new data.feipData.ServiceHistory[]{revision("publish",100,at(300,160)),revision("update",170,at(300,200))});
        for (int i=0;i<bad.size();i++) {
            var h=bad.get(i);
            assertThrows(IllegalArgumentException.class,()->check(500,h),"case "+i);
        }
    }
    @Test void theHallReadsFromTheDealersStartAndWatchesIt() throws Exception {
        Service s=dealer();
        var p=new HashMap<String,Object>((Map<String,Object>)s.getParams());
        p.put("start",at(1000,2000));
        s.setParams(p);
        assertThrows(IllegalArgumentException.class,()->Setup.start(s,Network.FCH),"only FBSP1V5 has starts");
        p.put("protocolDids",List.of(Setup.DEALER_DID,Setup.DEALER_V5_DID));
        assertEquals(1000L,Setup.start(s,Network.FCH));
        assertEquals(1000,Setup.from(1500,List.of(dealer(),s),Network.FCH));
        assertEquals(900,Setup.from(900,List.of(s),Network.FCH),"a start still to come");
        assertEquals(2000,Setup.from(2500,List.of(s),Network.BCH));
        Map<String,Long> fch=new HashMap<>(), bch=new HashMap<>();
        for (String pub:List.of(DEALER,VAULT,RECOVERY)) { fch.put(fid(pub),1L); bch.put(RegistrationCheck.address(Network.BCH,fid(pub)),1L); }
        Dealer d=Setup.dealer(HALL,s,fch,bch);
        assertEquals(List.of(1000L,2000L),List.of(d.fch().start(),d.bch().start()));
        Config c=new Config(HALL,List.of("owner"),new Tips(new Head(5,digest("f")),new Head(6,digest("b"))),List.of(d));
        Files.writeString(dir.resolve("hall.json"),JSON.toJson(c));
        assertEquals(c,Monitor.readWatch(dir));
        // A dealer without one is written, and bound to its database, exactly as before.
        assertFalse(JSON.toJson(Setup.dealer(HALL,dealer(),fch,bch)).contains("start"));
    }

    private static Cash cash(String id,int index,String owner,long value,long born,Long spent) {
        Cash c=new Cash();
        c.setBirthTxId(digest(id)); c.setBirthIndex(index); c.setOwner(owner); c.setValue(value);
        c.setBirthHeight(born); c.setSpendHeight(spent);
        return c;
    }
    @Test void fchBalancesCountCoinsUnspentAtTheStartBlockAndNeedBothServers() {
        List<String> roles=List.of(fid(DEALER),fid(VAULT),fid(RECOVERY));
        Set<String> set=Set.copyOf(roles);
        var rows=List.of(cash("a",0,roles.get(0),1000,50,null),cash("a",1,roles.get(1),70,50,101L),
                cash("b",0,roles.get(0),500,60,100L),cash("c",0,roles.get(0),30,100,null));
        var one=Setup.coins(rows,set,100);
        // Spent in the start block: gone. Spent in the next one: still there.
        assertEquals(Map.of(roles.get(0),1030L,roles.get(1),70L,roles.get(2),0L),Setup.balances(one,one,roles));
        var missing=Setup.coins(rows.subList(0,3),set,100);
        assertThrows(IllegalArgumentException.class,()->Setup.balances(one,missing,roles));
        var vaultOnly=Setup.coins(rows.subList(1,2),set,100);
        assertThrows(IllegalArgumentException.class,()->Setup.balances(vaultOnly,vaultOnly,roles));
        assertThrows(IllegalArgumentException.class,()->Setup.coins(rows,set,99),"a coin born after the start");
        assertThrows(IllegalArgumentException.class,()->Setup.coins(List.of(cash("a",0,"other",1,1,null)),set,100));
    }

    private static String le(long v,int bytes) {
        var b=new StringBuilder();
        for (int i=0;i<bytes;i++) b.append(String.format("%02x",v>>8*i&0xff));
        return b.toString();
    }
    private static String reversed(String id) {
        var b=new StringBuilder();
        for (int i=62;i>=0;i-=2) b.append(id,i,i+2);
        return b.toString();
    }
    private static String tx(String spends,int index,String address,long... values) {
        var b=new StringBuilder("01000000"+"01"+reversed(spends)+le(index,4)+"00"+"ffffffff"+le(values.length,1));
        String hash=HexFormat.of().formatHex(KeyTools.addrToHash160(address));
        for (long v:values) b.append(le(v,8)).append("19").append("76a914").append(hash).append("88ac");
        return b.append("00000000").toString();
    }
    @Test void bchBalanceFollowsFromHashedTransactionsBothSourcesName() throws Exception {
        String address=RegistrationCheck.address(Network.BCH,fid(DEALER)), other=fid(VAULT);
        String a=tx(digest("x"),0,fid(DEALER),1000,2000), idA=BlockProof.hash(HexFormat.of().parseHex(a));
        String b=tx(idA,0,other,900), idB=BlockProof.hash(HexFormat.of().parseHex(b));
        String c=tx(idA,1,other,1900), idC=BlockProof.hash(HexFormat.of().parseHex(c));
        Map<String,Integer> heights=new LinkedHashMap<>(Map.of(idA,90,idB,100,idC,101));
        Map<String,String> raw=new HashMap<>(Map.of(idA,a,idB,b,idC,c));
        Get electrum=url->{
            var row=new JsonObject();
            if (url.startsWith(ELECTRUM+"history/")) {
                assertEquals(ELECTRUM+"history/"+BchHistory.scriptHash(address),url);
                var list=new JsonArray();
                heights.forEach((id,h)->{ var e=new JsonObject(); e.addProperty("tx_hash",id); e.addProperty("height",h); list.add(e); });
                row.add("history",list);
            } else row.addProperty("hex",raw.get(url.substring((ELECTRUM+"tx/").length())));
            return row;
        };
        var actorRows=new LinkedHashMap<>(heights);
        int[] pages={0};
        Get actor=url->{
            var row=new JsonObject();
            row.addProperty("cashAddress","bitcoincash:"+address);
            row.addProperty("currentPage",0);
            row.addProperty("pagesTotal",pages[0]);
            var list=new JsonArray();
            actorRows.forEach((id,h)->{
                var t=new JsonObject(); t.addProperty("txid",id); t.addProperty("blockheight",h);
                var pair=new JsonArray(); pair.add(t); pair.add(200); list.add(pair);
            });
            row.add("txs",list);
            return row;
        };
        assertEquals(3000,Setup.bchBalance(electrum,actor,address,99));
        assertEquals(2000,Setup.bchBalance(electrum,actor,address,100));
        assertEquals(0,Setup.bchBalance(electrum,actor,address,101));
        assertEquals(0,Setup.bchBalance(electrum,actor,address,89));
        pages[0]=1;
        assertThrows(IllegalArgumentException.class,()->Setup.bchBalance(electrum,actor,address,100));
        pages[0]=0;
        actorRows.remove(idB);
        assertThrows(IllegalArgumentException.class,()->Setup.bchBalance(electrum,actor,address,100),"a spend one source hides");
        actorRows.put(idB,100);
        raw.put(idA,tx(digest("x"),0,fid(DEALER),9000,2000));
        assertThrows(IllegalArgumentException.class,()->Setup.bchBalance(electrum,actor,address,100),"altered bytes");
    }

    @Test void setupNeverReplacesAConfiguration() throws Exception {
        Files.writeString(dir.resolve("hall.json"),"mine");
        assertThrows(IllegalArgumentException.class,()->Setup.run(new String[]{"--setup",dir.toString(),HALL,SID}));
        assertEquals("mine",Files.readString(dir.resolve("hall.json")));
    }
}
