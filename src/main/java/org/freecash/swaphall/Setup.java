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
    /** FBSP1V5: the first dealer rules that include FCH/DOGE. */
    static final String DEALER_V5_DID="1e11f20604ca62e7e5690b3a7c58845d6f106921a4cdb66ce9d3f673f39e14b8";
    /** FBSP1V6 and FBSP2V6: how a dealer pays its hall, and what the hall collects. */
    static final String DEALER_V6_DID="44e1c2221da760b4f85fd539fd8248a7500d0e868c73afaf8683085e269e8337",
            HALL_V6_DID="ba3ba076a464c3b287984509c77e632a79adc69dedd290cea7a712caa260119b";
    /** The dealer rules a pair needs. */
    static String dealerDid(Network quote) { return quote==Network.BCH?DEALER_DID:DEALER_V5_DID; }
    /** How far behind the lower tip a new hall starts: each chain's own reorganization protection. */
    static final int FCH_MARGIN=30, BCH_MARGIN=10, DOGE_MARGIN=120;
    static int margin(Network n) { return switch (n) { case FCH -> FCH_MARGIN; case BCH -> BCH_MARGIN; case DOGE -> DOGE_MARGIN; }; }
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
    static Dealer dealer(String hallSid,Service s,Map<String,Long> fch,Map<String,Long> other) {
        JsonObject p=params(s);
        Network quote=quote(s);
        require(hallSid.equals(text(p,"swapHallId")),"Dealer "+s.getId()+" names another hall");
        String vault=KeyTools.pubkeyToFchAddr(text(p,"vaultPubkey")), recovery=KeyTools.pubkeyToFchAddr(text(p,"recoveryPubkey"));
        JsonObject limits=p.getAsJsonObject("limits");
        require(limits!=null,"No limits published by dealer "+s.getId());
        List<String> roles=List.of(s.getDealer(),vault,recovery);
        return new Dealer(s.getId(),s.getOwner(),hallSid,s.getLastTxId(),(int)units(p,"swapFee"),(int)units(p,"hallFee"),
                side(roles,limits.getAsJsonObject("FCH"),fch,start(s,Network.FCH)),
                quote==Network.BCH?side(addresses(quote,roles),limits.getAsJsonObject("BCH"),other,start(s,quote)):null,
                quote==Network.DOGE?side(addresses(quote,roles),limits.getAsJsonObject("DOGE"),other,start(s,quote)):null);
    }
    private static List<String> addresses(Network n,List<String> fids) {
        return fids.stream().map(f->RegistrationCheck.address(n,f)).toList();
    }
    /** The coin a dealer pairs with FCH. */
    static Network quote(Service s) {
        String pair=JSON.toJson(params(s).get("pair"));
        for (Network n:List.of(Network.BCH,Network.DOGE)) if (JSON.toJson(List.of("FCH",n.name())).equals(pair)) return n;
        throw new IllegalArgumentException("Unsupported pair of dealer "+s.getId());
    }
    /** The block after which the dealer's payments are swaps on a chain (FBSP1V5, "Start heights"), or null. */
    static Long start(Service s,Network n) {
        JsonObject p=params(s);
        if (!p.has("start")) return null;
        require(p.get("start").isJsonObject() && p.getAsJsonObject("start").keySet().equals(Set.of("FCH",quote(s).name()))
                && p.has("protocolDids") && p.getAsJsonArray("protocolDids").contains(new JsonPrimitive(DEALER_V5_DID)),
                "Unsupported start published by dealer "+s.getId());
        return units(p.getAsJsonObject("start"),n.name());
    }
    /** The block a hall reads from: never after a dealer's start, or it would miss that dealer's first payments. */
    static long from(long latest,List<Service> dealers,Network n) {
        long from=latest;
        for (Service s:dealers) { Long at=start(s,n); if (at!=null) from=Math.min(from,at); }
        return from;
    }
    /** The times of consecutive blocks of the coin paired with FCH, which both its sources agree on. */
    interface Times { List<Long> read(long from,long to) throws Exception; }

    /** Every publication and update of a service, oldest first, as one FAPI server reports them. */
    static List<data.feipData.ServiceHistory> history(FapiClient c,String sid) {
        var q=new data.apipData.Fcdsl();
        q.setEntity(constants.IndicesNames.SERVICE_HISTORY);
        q.addNewQuery().addNewTerms().addNewFields("sid").addNewValues(sid);
        q.addSort(constants.FieldNames.HEIGHT,constants.Values.ASC);
        q.addSort("index",constants.Values.ASC);
        q.addSize(500);
        FapiResponse r=c.query("base.search",q);
        require(r!=null && Integer.valueOf(fapi.FapiCode.SUCCESS).equals(r.getCode()) && r.getTotal()!=null,"No history of service "+sid);
        List<data.feipData.ServiceHistory> h=utils.ObjectUtils.objectToList(r.getData(),data.feipData.ServiceHistory.class);
        require(h!=null && h.size()==r.getTotal() && h.size()<500,"Incomplete history of service "+sid);
        return h;
    }

    /**
     * Refuses a dealer whose start heights were set or changed against FBSP1V5 ("Start heights"): they come
     * with the publication, lie in the future when published, and are only ever postponed before they are reached.
     */
    static void checkStart(Service current,List<data.feipData.ServiceHistory> history,Network quote,long tip,Times times) throws Exception {
        String bad="Dealer "+current.getId()+" broke the rules for its start heights: ";
        long[] start=null;
        String owner=null;
        for (var h:history) {
            boolean first="publish".equals(h.getOp());
            if (first) { require(owner==null,bad+"published twice"); owner=h.getSigner(); }
            else if (!"update".equals(h.getOp())) continue;
            if (owner==null || !owner.equals(h.getSigner())) continue;
            require(h.getHeight()!=null && h.getTime()!=null,bad+"a revision without its block");
            Service revision=new Service();
            revision.setId(current.getId()); revision.setParams(h.getParams());
            Long fch=h.getParams()==null?null:start(revision,Network.FCH), other=fch==null?null:start(revision,quote);
            if (first) {
                if (fch==null) continue;
            } else {
                require((start==null)==(fch==null),bad+"an update adds or drops it");
                if (fch==null || start[0]==fch && start[1]==other) continue;
                require(fch>=start[0] && other>=start[1] && h.getHeight()<start[0],bad+"changed other than by postponing it in time");
                if (start[1]<=tip) require(times.read(start[1],start[1]).get(0)>h.getTime(),bad+"postponed after "+quote+" had reached it");
            }
            require(fch>h.getHeight() && other>=11,bad+"it was not in the future");
            // Later blocks are later still. The median time rule keeps a payment's block from looking older than the terms.
            if (other<=tip) for (long t:times.read(other-10,other)) require(t>h.getTime(),bad+"it came less than 11 "+quote+" blocks after its publication");
            start=new long[]{fch,other};
        }
        require(owner!=null,"No publication of dealer "+current.getId());
        require(Objects.equals(start==null?null:start[0],start(current,Network.FCH))
                && Objects.equals(start==null?null:start[1],start(current,quote)),bad+"its history and its current record differ");
    }

    private static Side side(List<String> roles,JsonObject l,Map<String,Long> balances,Long start) {
        require(l!=null && l.keySet().equals(ServiceHistory.LIMIT_FIELDS),"Missing or extra asset limits");
        for (String a:roles) require(balances.containsKey(a),"No opening balance for "+a);
        return new Side(roles.get(0),roles.get(1),roles.get(2),balances.get(roles.get(0)),balances.get(roles.get(1)),
                balances.get(roles.get(2)),Math.toIntExact(units(l,"confirmations")),units(l,"feeRate"),
                units(l,"minOutput"),Math.toIntExact(units(l,"exposureBps")),null,start);
    }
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
        String script="76a914"+HexFormat.of().formatHex(BchHistory.hash160(address))+"88ac";
        return balance(electrum,ids.keySet(),script,true);
    }
    /** A DOGE address's balance as of a block, from the history both operators name. */
    static long dogeBalance(BchElectrum a,BchElectrum b,String address,long height) throws Exception {
        var ids=DogeHistory.history(a,address,0,height);
        require(ids.equals(DogeHistory.history(b,address,0,height)),"The DOGE operators disagree on the history of "+address);
        return balance(a,ids.keySet(),DogeHistory.script(address),false);
    }
    /** What a script holds after the given transactions, each checked by its hash. */
    private static long balance(Get electrum,Set<String> ids,String script,boolean tokens) throws Exception {
        Map<String,Long> coins=new HashMap<>();
        Set<String> spent=new HashSet<>();
        for (String id:ids) {
            require(hex(id),"Invalid transaction ID");
            byte[] raw=HexFormat.of().parseHex(electrum.read(ELECTRUM+"tx/"+id).get("hex").getAsString());
            require(id.equals(BlockProof.hash(raw)),"Transaction ID and bytes differ");
            var tx=RawTx.parse(raw,tokens);
            for (var in:tx.inputs()) spent.add(in.id()+":"+in.index());
            for (int i=0;i<tx.outputs().size();i++)
                if (tx.outputs().get(i).script().equals(script)) coins.put(id+":"+i,tx.outputs().get(i).units());
        }
        long sum=0;
        for (var c:coins.entrySet()) if (!spent.contains(c.getKey())) sum=Math.addExact(sum,c.getValue());
        return sum;
    }

    // --- the commands

    /**
     * {@code --setup configDir HALL_SID DEALER_SID[,DEALER_SID] [FCH_HEIGHT OTHER_HEIGHT]}. The dealers of one
     * call have one pair. The hall's first pair goes into hall.json, a second one into hall-doge.json or hall-bch.json.
     */
    static void run(String[] args) throws Exception {
        Path dir=Path.of(args[1]), settings=dir.resolve("monitor.json"), key=dir.resolve("hall.key");
        String hallSid=args[2];
        List<String> sids=List.of(args[3].split(","));
        require(hex(hallSid) && sids.stream().allMatch(Model::hex) && Set.copyOf(sids).size()==sids.size(),
                "Give the hall's SID and the dealers' SIDs as 64 lowercase hex digits");
        Files.createDirectories(dir);
        Network first=firstPair(dir);
        try (ReadSession session=new ReadSession()) {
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

            Set<Network> quotes=new HashSet<>();
            for (String sid:sids) quotes.add(quote(service(records,sid)));
            require(quotes.size()==1,"Set up one pair at a time: these dealers have different pairs");
            Network quote=quotes.iterator().next();
            String did=dealerDid(quote);
            Path file=dir.resolve("hall.json");
            if (first!=null && first!=quote) file=dir.resolve("hall-"+quote.key()+".json");
            require(!Files.exists(file),file+" exists already. This command never replaces a hall's configuration");

          try (Other chain=quote==Network.BCH?new BchSetup(sids.size()):new DogeSetup()) {
            List<Block> tips=new ArrayList<>();
            for (FapiClient c:registries) tips.add(new UpstreamChainSource(()->c,"SwapHall setup").bestBlock());
            for (String sid:sids) {
                var one=history(registries.get(0),sid);
                require(JSON.toJson(one).equals(JSON.toJson(history(registries.get(1),sid))),"The FAPI servers disagree on the history of dealer "+sid);
                checkStart(service(records,sid),one,quote,chain.tip(),chain::times);
            }
            long fchTip=Math.min(tips.get(0).getHeight(),tips.get(1).getHeight());
            long otherTip=chain.tip();
            List<Service> published=sids.stream().map(sid->service(records,sid)).toList();
            long fch=args.length==6?Long.parseLong(args[4]):from(fchTip-FCH_MARGIN,published,Network.FCH);
            long other=args.length==6?Long.parseLong(args[5]):from(otherTip-margin(quote),published,quote);
            require(from(fch,published,Network.FCH)==fch && from(other,published,quote)==other,
                    "Start at or before the dealers' published start heights, or their first payments would be missed");
            require(fch>0 && fch<=fchTip-FCH_MARGIN && other>0 && other<=otherTip-margin(quote),
                    "Start at least "+FCH_MARGIN+" FCH and "+margin(quote)+" "+quote+" blocks behind the tips");
            Tips start=Tips.of(MonitorSources.fchHeads(fch,fch).get(0),quote,chain.head(other));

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
                Map<String,Long> fchUnits=balances(coins.get(0),coins.get(1),roles), otherUnits=new HashMap<>();
                for (String a:addresses(quote,roles)) otherUnits.put(a,chain.balance(a,other));
                Dealer d=dealer(hallSid,s,fchUnits,otherUnits);
                for (int i=0;i<2;i++) {
                    Freer master=registries.get(i).getFreer(s.getDealer());
                    var result=RegistrationCheck.compare(d,did,records.get(i).get(sid),master);
                    require(result==RegistrationCheck.Result.CURRENT_FIELDS_MATCH,
                            "Dealer "+sid+" is not ready for this hall: "+result+" on "+SERVERS.get(i)
                            +". It must be active, follow "+(quote==Network.BCH?"FBSP1V3":"FBSP1V5")+", list this hall in services and have its owner as master");
                }
                dealers.add(d);
            }
            Config config=new Config(hallSid,List.copyOf(new TreeSet<>(dealers.stream().map(Dealer::owner).toList())),start,dealers);
            for (Dealer d:dealers) require(RegistrationCheck.pairedAddresses(d),"Unpaired dealer addresses");
            // The coins were read by height: the start blocks must still be the same ones.
            require(start.fch().equals(MonitorSources.fchHeads(fch,fch).get(0)),"The FCH start block changed. Run this again");
            Files.writeString(file,PRETTY.toJson(config)+"\n",StandardOpenOption.CREATE_NEW);
            Monitor.readPairs(dir);
            if (!Files.exists(settings)) Files.writeString(settings,
                    "{\"mode\":\"WATCH\",\"intervalSeconds\":60,\"bchIntervalSeconds\":120,\"port\":8787}\n",StandardOpenOption.CREATE_NEW);
            boolean watch=Monitor.readSettings(dir).mode()==Monitor.Mode.WATCH;
            print(hall,config,Files.exists(key));
            System.out.println("Written: "+file+(watch?"":". Set \"mode\" to \"WATCH\" in "+settings));
          }
        }
    }
    /** The pair already in hall.json, or null. A file that can't be read, or a second pair, is never touched. */
    private static Network firstPair(Path dir) {
        if (!Files.exists(dir.resolve("hall.json"))) return null;
        try {
            var pairs=Monitor.readPairs(dir);
            require(pairs.size()==1,"This hall already has two pairs. This command never replaces a hall's configuration");
            return pairs.get("").quote();
        } catch (IllegalArgumentException e) { throw e; }
        catch (Exception e) { throw new IllegalArgumentException(dir.resolve("hall.json")+" exists and can't be read. It is left as it is"); }
    }
    /** The two sources of the coin paired with FCH. */
    private interface Other extends AutoCloseable {
        long tip() throws Exception;
        Head head(long height) throws Exception;
        long balance(String address,long height) throws Exception;
        List<Long> times(long from,long to) throws Exception;
        @Override void close();
    }
    private static final class BchSetup implements Other {
        final BchElectrum electrum=electrum();
        final Http actor;
        BchSetup(int dealers) { actor=new Http(0,20+40*dealers,0); }
        public long tip() throws Exception {
            return Math.min(number(electrum.read(BchElectrum.TIP),"height"),
                    number(actor.read(ACTOR+"blockchain/getBlockchainInfo"),"blocks"));
        }
        public Head head(long h) throws Exception { return MonitorSources.bchHeads(ELECTRUM,electrum,actor,h,h).get(0); }
        public long balance(String a,long h) throws Exception { return bchBalance(electrum,actor,a,h); }
        public List<Long> times(long from,long to) throws Exception { return MonitorSources.bchTimes(ELECTRUM,electrum,actor,from,to); }
        public void close() { electrum.close(); }
    }
    private static final class DogeSetup implements Other {
        final BchElectrum a=DogeHistory.open(MonitorSources.dogeOperators().get(0),5000),
                b=DogeHistory.open(MonitorSources.dogeOperators().get(1),5000);
        public long tip() throws Exception { return Math.min(DogeHistory.tip(a).height(),DogeHistory.tip(b).height()); }
        public Head head(long h) throws Exception { return MonitorSources.agreed(DogeHistory.heads(a,h,h),DogeHistory.heads(b,h,h)).get(0); }
        public long balance(String address,long h) throws Exception { return dogeBalance(a,b,address,h); }
        public List<Long> times(long from,long to) throws Exception {
            var one=DogeHistory.headers(a,from,to);
            require(one.equals(DogeHistory.headers(b,from,to)),"The DOGE operators disagree on blocks "+from+" to "+to);
            return one.stream().map(BlockProof.RawHeader::time).toList();
        }
        public void close() { a.close(); b.close(); }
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
        System.out.println("Starts after FCH block "+c.start().fch().height()+" and "+c.quote()+" block "+c.start().get(c.quote()).height());
        for (Dealer d:c.dealers()) {
            System.out.println("Dealer "+d.sid()+"\n  owner "+d.owner()+", terms "+d.revision());
            for (Network n:c.networks()) for (Role r:Role.values())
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
