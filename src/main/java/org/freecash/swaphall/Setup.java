package org.freecash.swaphall;

import com.google.gson.*;
import core.crypto.KeyTools;
import data.fchData.Block;
import data.fchData.Cash;
import data.fchData.Freer;
import data.feipData.Service;
import fapi.chain.UpstreamChainSource;
import fapi.client.FapiClient;
import fapi.message.FapiResponse;

import java.io.IOException;
import java.net.URI;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.*;

import static org.freecash.swaphall.BchCheck.*;
import static org.freecash.swaphall.Model.*;

/**
 * Prepares a new hall for its operator. Everything it writes comes from the published services and
 * from two sources per chain that must agree; it never overwrites a file, and it signs, sends and
 * publishes nothing. The operator reviews the result before starting the hall.
 */
final class Setup {
    private Setup() {}
    /** FBSP1V3, the dealer rules this hall checks. A service may list later versions beside it. */
    static final String DEALER_DID="0f7de57eea08886f0b5e008158b6045b688e44876e8f189ee9f07ab71aead414";
    /** How far behind the lower tip a new hall starts: each chain's own reorganization protection. */
    static final int FCH_MARGIN=30, BCH_MARGIN=10;
    private static final Gson PRETTY=new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final List<String> SERVERS=List.copyOf(new TreeSet<>(ReadSession.FAPI.keySet()));

    /** The hall as published: its key's FID and its FUDP address. */
    record Hall(String sid,String owner,String fid,String url) {}

    // --- the hall key

    static void newKey(Path file) throws IOException {
        byte[] key=new byte[32];
        String fid,pubkey;
        do {
            new SecureRandom().nextBytes(key);
        } while (!valid(key));
        pubkey=HexFormat.of().formatHex(KeyTools.prikeyToPubkey(key));
        fid=KeyTools.pubkeyToFchAddr(pubkey);
        // Created readable by its owner only, and never over an existing file.
        Files.createFile(file,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(file,HexFormat.of().formatHex(key)+"\n");
        Arrays.fill(key,(byte)0);
        System.out.println("Hall key saved in "+file+". Keep a copy offline: it is your hall's identity, and priced calls pay its FID.");
        System.out.println("dealer:       "+fid);
        System.out.println("dealerPubkey: "+pubkey);
    }
    static boolean valid(byte[] key) {
        var n=new java.math.BigInteger("fffffffffffffffffffffffffffffffebaaedce6af48a03bbfd25e8cd0364141",16);
        var k=new java.math.BigInteger(1,key);
        return k.signum()>0 && k.compareTo(n)<0;
    }
    static String keyFid(Path file) throws IOException {
        String hex=Files.readString(file).trim();
        require(hex.matches("[0-9a-f]{64}"),"The hall key file must hold 64 lowercase hex digits");
        return KeyTools.pubkeyToFchAddr(HexFormat.of().formatHex(KeyTools.prikeyToPubkey(HexFormat.of().parseHex(hex))));
    }

    // --- the published records

    static <T> T agreed(List<T> answers,String what) {
        require(answers.size()==2 && answers.get(0)!=null && answers.get(1)!=null,"Not found on both FAPI servers: "+what);
        require(JSON.toJson(answers.get(0)).equals(JSON.toJson(answers.get(1))),"The FAPI servers disagree on "+what);
        return answers.get(0);
    }

    static Hall hall(String sid,Service s) {
        require(sid.equals(s.getId()) && Boolean.TRUE.equals(s.getActive()) && !Boolean.TRUE.equals(s.getClosed()),
                "The hall service is not active");
        require("FAPI@No1_NrC7".equals(s.getType()) && s.getComponents()!=null
                && s.getComponents().contains(SwapComponent.TYPE),"The hall service is not a "+SwapComponent.TYPE+" FAPI service");
        String pubkey=s.getDealerPubkey();
        require(pubkey!=null && pubkey.matches("0[23][0-9a-f]{64}")
                && KeyTools.pubkeyToFchAddr(pubkey).equals(s.getDealer()),"The hall's dealerPubkey is not its dealer FID");
        String api=s.getHome()==null?null:s.getHome().get("api");
        URI uri=null;
        try { uri=api==null?null:new URI(api); } catch (java.net.URISyntaxException ignored) {}
        require(uri!=null && "fudp".equals(uri.getScheme()) && uri.getHost()!=null && uri.getPort()>0 && uri.getPort()<=65535,
                "The hall's home.api is not fudp://host:port");
        return new Hall(sid,s.getOwner(),s.getDealer(),"fudp://"+uri.getHost()+":"+uri.getPort());
    }

    /** One dealer as it goes into hall.json, from its published service and the balances at the start. */
    static Dealer dealer(String hallSid,Service s,Map<String,Long> fch,Map<String,Long> bch) {
        JsonObject p=params(s);
        require(JSON.toJson(List.of("FCH","BCH")).equals(JSON.toJson(p.get("pair"))),"Unsupported pair of dealer "+s.getId());
        require(hallSid.equals(text(p,"swapHallId")),"Dealer "+s.getId()+" names another hall");
        String vault=KeyTools.pubkeyToFchAddr(text(p,"vaultPubkey")), recovery=KeyTools.pubkeyToFchAddr(text(p,"recoveryPubkey"));
        JsonObject limits=p.getAsJsonObject("limits");
        require(limits!=null,"No limits published by dealer "+s.getId());
        List<String> roles=List.of(s.getDealer(),vault,recovery);
        return new Dealer(s.getId(),s.getOwner(),hallSid,s.getLastTxId(),(int)units(p,"swapFee"),(int)units(p,"hallFee"),
                side(roles,limits.getAsJsonObject("FCH"),fch),
                side(roles.stream().map(Setup::cashAddr).toList(),limits.getAsJsonObject("BCH"),bch));
    }
    private static Side side(List<String> roles,JsonObject l,Map<String,Long> balances) {
        require(l!=null && l.keySet().equals(ServiceHistory.LIMIT_FIELDS),"Missing or extra asset limits");
        for (String a:roles) require(balances.containsKey(a),"No opening balance for "+a);
        return new Side(roles.get(0),roles.get(1),roles.get(2),balances.get(roles.get(0)),balances.get(roles.get(1)),
                balances.get(roles.get(2)),Math.toIntExact(units(l,"confirmations")),units(l,"feeRate"),
                units(l,"minOutput"),Math.toIntExact(units(l,"exposureBps")));
    }
    static String cashAddr(String fid) { return KeyTools.hash160ToBchBech32Addr(KeyTools.addrToHash160(fid)); }
    static List<String> roles(Service s) {
        JsonObject p=params(s);
        return List.of(s.getDealer(),KeyTools.pubkeyToFchAddr(text(p,"vaultPubkey")),
                KeyTools.pubkeyToFchAddr(text(p,"recoveryPubkey")));
    }
    private static JsonObject params(Service s) {
        require(s.getParams()!=null && JSON.toJsonTree(s.getParams()).isJsonObject(),"Dealer "+s.getId()+" has no params");
        return JSON.toJsonTree(s.getParams()).getAsJsonObject();
    }
    private static String text(JsonObject o,String field) {
        require(o.has(field) && o.get(field).isJsonPrimitive(),"Missing published field "+field);
        return o.get(field).getAsString();
    }
    private static long units(JsonObject o,String field) {
        String v=text(o,field);
        require(v.matches("0|[1-9][0-9]{0,17}"),"Invalid published field "+field);
        return Long.parseLong(v);
    }

    // --- opening balances

    /**
     * One dealer's coins as of a block: every coin of its three FIDs born by then, with whether it was
     * spent by then. They are searched together, because the servers answer an empty search like a
     * failed one: the dealer key has coins (it declared its master), so the search is never empty and
     * a FID missing from it has none.
     */
    record Coin(String owner,long units,boolean spent) {}
    static Map<String,Coin> coins(List<Cash> rows,Set<String> fids,long height) {
        Map<String,Coin> coins=new TreeMap<>();
        for (Cash c:rows) {
            require(fids.contains(c.getOwner()) && hex(c.getBirthTxId()) && c.getBirthIndex()!=null && c.getValue()!=null
                    && c.getValue()>=0 && c.getBirthHeight()!=null && c.getBirthHeight()<=height,"Unexpected FCH coin");
            boolean spent=c.getSpendHeight()!=null && c.getSpendHeight()>0 && c.getSpendHeight()<=height;
            require(coins.put(c.getBirthTxId()+":"+c.getBirthIndex(),new Coin(c.getOwner(),c.getValue(),spent))==null,"Repeated FCH coin");
        }
        return coins;
    }
    static Map<String,Long> balances(Map<String,Coin> a,Map<String,Coin> b,List<String> fids) {
        require(a.equals(b),"The FAPI servers disagree on the coins of the dealer "+fids.get(0));
        require(a.values().stream().anyMatch(c->c.owner().equals(fids.get(0))),"The dealer key had no coin yet at the start block");
        Map<String,Long> sums=new HashMap<>();
        for (String fid:fids) sums.put(fid,0L);
        for (Coin c:a.values()) if (!c.spent()) sums.merge(c.owner(),c.units(),Math::addExact);
        return sums;
    }

    /**
     * A CashAddr's balance as of a block. Electrum and ActorForth must name the same confirmed
     * transactions; each one's bytes are hashed to its ID, and the balance follows from them.
     */
    static long bchBalance(Get electrum,Get actor,String address,long height) throws Exception {
        BchHistory.validateAddress(address);
        Map<String,Long> ids=new TreeMap<>(), other=new TreeMap<>();
        for (JsonElement e:electrum.read(ELECTRUM+"history/"+BchHistory.scriptHash(address)).getAsJsonArray("history")) {
            var row=e.getAsJsonObject();
            long h=number(row,"height");
            if (h>0 && h<=height) ids.put(row.get("tx_hash").getAsString(),h);
        }
        var reply=actor.read(ACTOR+"address/transactions/bitcoincash:"+address);
        require(("bitcoincash:"+address).equals(reply.get("cashAddress").getAsString()) && number(reply,"currentPage")==0
                && number(reply,"pagesTotal")==0,"ActorForth's history of "+address+" has more than one page");
        for (JsonElement e:reply.getAsJsonArray("txs")) {
            var pair=e.getAsJsonArray();
            require(pair.size()==2 && pair.get(1).getAsInt()==200,"Failed ActorForth history item");
            var tx=pair.get(0).getAsJsonObject();
            if (!tx.has("blockheight")) continue;
            long h=number(tx,"blockheight");
            if (h>0 && h<=height) other.put(tx.get("txid").getAsString(),h);
        }
        require(ids.equals(other),"The BCH sources disagree on the history of "+address);
        Map<String,Long> coins=new HashMap<>();
        Set<String> spent=new HashSet<>();
        for (String id:ids.keySet()) {
            require(hex(id),"Invalid BCH transaction ID");
            byte[] raw=HexFormat.of().parseHex(electrum.read(ELECTRUM+"tx/"+id).get("hex").getAsString());
            require(id.equals(BlockProof.hash(raw)),"BCH transaction ID and bytes differ");
            var tx=BchRawTx.parse(raw);
            for (var in:tx.inputs()) spent.add(in.id()+":"+in.index());
            for (int i=0;i<tx.outputs().size();i++) {
                var out=tx.outputs().get(i);
                if (out.script().matches("76a914[0-9a-f]{40}88ac") && address.equals(KeyTools.hash160ToBchBech32Addr(
                        HexFormat.of().parseHex(out.script().substring(6,46))))) coins.put(id+":"+i,out.units());
            }
        }
        long sum=0;
        for (var c:coins.entrySet()) if (!spent.contains(c.getKey())) sum=Math.addExact(sum,c.getValue());
        return sum;
    }

    // --- the commands

    /** {@code --setup configDir HALL_SID DEALER_SID[,DEALER_SID] [FCH_HEIGHT BCH_HEIGHT]} */
    static void run(String[] args) throws Exception {
        Path dir=Path.of(args[1]), file=dir.resolve("hall.json"), settings=dir.resolve("monitor.json"), key=dir.resolve("hall.key");
        String hallSid=args[2];
        List<String> sids=List.of(args[3].split(","));
        require(hex(hallSid) && sids.stream().allMatch(Model::hex) && Set.copyOf(sids).size()==sids.size(),
                "Give the hall's SID and the dealers' SIDs as 64 lowercase hex digits");
        require(!Files.exists(file),file+" exists already. This command never replaces a hall's configuration");
        Files.createDirectories(dir);
        try (ReadSession session=new ReadSession(); BchElectrum electrum=electrum()) {
            List<FapiClient> registries=new ArrayList<>();
            List<ReadSession.Metered> readers=new ArrayList<>();
            for (String host:SERVERS) {
                registries.add(session.registry("fudp://"+host+":8500"));
                readers.add(session.connect("fudp://"+host+":8500",40));
            }
            FchHistory.distinct(readers.get(0),readers.get(1));
            List<String> all=new ArrayList<>(sids);
            all.add(hallSid);
            List<Map<String,Service>> records=new ArrayList<>();
            for (FapiClient c:registries) records.add(new UpstreamChainSource(()->c,"SwapHall setup").services(all));
            Hall hall=hall(hallSid,service(records,hallSid));
            if (Files.exists(key)) require(hall.fid().equals(keyFid(key)),
                    key+" is not the key your hall publishes. Its FID is "+keyFid(key)+", the published dealer is "+hall.fid());

            Http actor=new Http(0,20+3*sids.size(),0);
            List<Block> tips=new ArrayList<>();
            for (FapiClient c:registries) tips.add(new UpstreamChainSource(()->c,"SwapHall setup").bestBlock());
            long fchTip=Math.min(tips.get(0).getHeight(),tips.get(1).getHeight());
            long bchTip=Math.min(number(electrum.read(BchElectrum.TIP),"height"),
                    number(actor.read(ACTOR+"blockchain/getBlockchainInfo"),"blocks"));
            long fch=args.length==6?Long.parseLong(args[4]):fchTip-FCH_MARGIN;
            long bch=args.length==6?Long.parseLong(args[5]):bchTip-BCH_MARGIN;
            require(fch>0 && fch<=fchTip-FCH_MARGIN && bch>0 && bch<=bchTip-BCH_MARGIN,
                    "Start at least "+FCH_MARGIN+" FCH and "+BCH_MARGIN+" BCH blocks behind the tips");
            Tips start=new Tips(MonitorSources.fchHeads(fch,fch).get(0),
                    MonitorSources.bchHeads(ELECTRUM,electrum,actor,bch,bch).get(0));

            List<Dealer> dealers=new ArrayList<>();
            for (String sid:sids) {
                Service s=service(records,sid);
                List<String> roles=roles(s);
                roles.forEach(FchHistory::validateAddress);
                Set<String> fids=new TreeSet<>(roles);
                require(fids.size()==3,"The dealer, vault and Recovery keys must differ");
                List<Map<String,Coin>> coins=new ArrayList<>();
                for (var c:readers) coins.add(coins(new FapiSource(()->c,500,null).search(c,constants.IndicesNames.CASH,
                        constants.FieldNames.BIRTH_HEIGHT,0,fch,fids,Cash.class),fids,fch));
                Map<String,Long> fchUnits=balances(coins.get(0),coins.get(1),roles), bchUnits=new HashMap<>();
                for (String fid:roles) bchUnits.put(cashAddr(fid),bchBalance(electrum,actor,cashAddr(fid),bch));
                Dealer d=dealer(hallSid,s,fchUnits,bchUnits);
                for (int i=0;i<2;i++) {
                    Freer master=registries.get(i).getFreer(s.getDealer());
                    var result=RegistrationCheck.compare(d,DEALER_DID,records.get(i).get(sid),master);
                    require(result==RegistrationCheck.Result.CURRENT_FIELDS_MATCH,
                            "Dealer "+sid+" is not ready for this hall: "+result+" on "+SERVERS.get(i)
                            +". It must be active, follow FBSP1V3, list this hall in services and have its owner as master");
                }
                dealers.add(d);
            }
            Config config=new Config(hallSid,List.copyOf(new TreeSet<>(dealers.stream().map(Dealer::owner).toList())),start,dealers);
            for (Dealer d:dealers) require(RegistrationCheck.pairedAddresses(d),"Unpaired dealer addresses");
            // The coins were read by height: the start blocks must still be the same ones.
            require(start.fch().equals(MonitorSources.fchHeads(fch,fch).get(0)),"The FCH start block changed. Run this again");
            Files.writeString(file,PRETTY.toJson(config)+"\n",StandardOpenOption.CREATE_NEW);
            Monitor.readWatch(dir);
            if (!Files.exists(settings)) Files.writeString(settings,
                    "{\"mode\":\"WATCH\",\"intervalSeconds\":60,\"bchIntervalSeconds\":120,\"port\":8787}\n",StandardOpenOption.CREATE_NEW);
            boolean watch=Monitor.readSettings(dir).mode()==Monitor.Mode.WATCH;
            print(hall,config,Files.exists(key));
            System.out.println("Written: "+file+(watch?"":". Set \"mode\" to \"WATCH\" in "+settings));
        }
    }
    private static Service service(List<Map<String,Service>> records,String sid) {
        return agreed(records.stream().map(r->r.get(sid)).toList(),"service "+sid);
    }
    private static BchElectrum electrum() {
        var configured=BchElectrum.fromEnvironment(5000);
        return configured!=null?configured:new BchElectrum(BchElectrum.DEFAULT_SERVERS,BchElectrum.TLS,5000);
    }
    private static void print(Hall hall,Config c,boolean key) {
        System.out.println("Hall "+hall.sid()+"\n  owner "+hall.owner()+", key "+hall.fid()+(key?" (matches hall.key)":" (no hall.key here to compare)")
                +"\n  address "+hall.url());
        System.out.println("Starts after FCH block "+c.start().fch().height()+" and BCH block "+c.start().bch().height());
        for (Dealer d:c.dealers()) {
            System.out.println("Dealer "+d.sid()+"\n  owner "+d.owner()+", terms "+d.revision());
            for (Network n:Network.values()) for (Role r:Role.values())
                System.out.println("  "+n+" "+r.name().toLowerCase(Locale.ROOT)+" "+d.side(n).address(r)+" "
                        +java.math.BigDecimal.valueOf(d.side(n).opening(r),8).toPlainString());
        }
    }

    /** {@code --check-hall HALL_SID}: a hall as wallets and dealers reach it, from any other machine. */
    static boolean check(String sid) throws Exception {
        require(hex(sid),"Give the hall's SID as 64 lowercase hex digits");
        try (ReadSession session=new ReadSession()) {
            List<Service> answers=new ArrayList<>();
            for (String host:SERVERS) {
                var c=session.registry("fudp://"+host+":8500");
                answers.add(new UpstreamChainSource(()->c,"SwapHall check").services(List.of(sid)).get(sid));
            }
            Hall hall=hall(sid,agreed(answers,"service "+sid));
            System.out.println("Published: "+hall.fid()+" at "+hall.url());
            FapiClient client;
            try { client=session.open(hall.url(),new ReadSession.Pin(sid,hall.fid())); }
            catch (IOException e) {
                System.out.println("NOT REACHED: "+e.getMessage()+". Check the service, its address, and that inbound UDP is open");
                return false;
            }
            FapiResponse health=client.simple("swap_hall.health");
            boolean ok=health!=null && Integer.valueOf(fapi.FapiCode.SUCCESS).equals(health.getCode());
            System.out.println(ok?"OK: the hall answers under its published key and is current"
                    :"REACHED, NOT SERVING: "+(health==null?"no answer":health.getCode()+" "+health.getMessage())
                    +". A new hall answers 503 until it has caught up with both chains");
            return ok;
        }
    }
}
