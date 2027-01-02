package org.freecash.swaphall;

import com.google.gson.JsonObject;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.freecash.swaphall.Model.*;
import static org.freecash.swaphall.MonitorSources.*;
import static org.freecash.swaphall.MonitorStore.*;

/** Continuous public monitoring. It signs nothing itself: {@link HallMoney} makes the hall's own payments, if the operator switched them on. */
final class Monitor implements AutoCloseable {
    enum Mode { PROVIDERS, WATCH }
    /**
     * intervalSeconds paces the rounds and FCH. BCH is read when bchIntervalSeconds has passed
     * since its last read, and in every round while it is behind or its last read failed.
     */
    record Settings(Mode mode,int intervalSeconds,int bchIntervalSeconds,int port) {
        Settings {
            require(mode!=null && intervalSeconds>=60 && intervalSeconds<=1800
                    && bchIntervalSeconds>=intervalSeconds && bchIntervalSeconds<=3600
                    && port>=1024 && port<=65535,"Invalid monitor settings");
        }
        Settings(Mode mode,int intervalSeconds,int port) { this(mode,intervalSeconds,intervalSeconds,port); }
    }
    /** Two of the three traces: FCH and the pair's other chain. */
    record Round(long startedAt,long finishedAt,long elapsedMs,String result,Trace fch,Trace bch,
                 Status checkpoint,long retryAfter,Trace doge) {
        List<Trace> traces() { return List.of(fch,bch!=null?bch:doge); }
    }
    record Health(String mode,boolean tradingEnabled,boolean readOnly,boolean serving,
                  String state,JsonObject latest,Totals totals,Map<String,Usage> providers) {}
    interface Fetch {
        Chain read(Network network,Head after,Set<String> watches,Trace trace) throws Exception;
        /** The blocks from..to both sources now agree on, to settle a hash conflict. */
        default List<Head> heads(Network network,long from,long to) throws Exception {
            throw new java.io.IOException("No block lookup");
        }
    }
    /**
     * The deepest reorganization followed without the operator: FCH's and BCH's own reorganization
     * protection. DOGE nodes have none, so there it is the depth the dealer reads back (FCH_DOGE design).
     */
    static int maxRollback(Network n) { return switch (n) { case FCH -> 30; case BCH -> 10; case DOGE -> 120; }; }
    /**
     * Two sources can name different blocks for a while during a reorganization. The monitor serves
     * nothing meanwhile and freezes at the sixth such round in a row, about an hour with the retry delays.
     */
    static final int CONFLICT_ROUNDS=6;
    private final Settings settings;
    private final MonitorStore store;
    private final Ledger ledger;
    private final Clock clock;
    private final ExecutorService pool=Executors.newFixedThreadPool(6,r->{
        var thread=new Thread(r,"swaphall-read");
        thread.setDaemon(true);
        return thread;
    });
    /** DOGE makes a block a minute, but nobody waits for a single one: read it no more often than this. */
    static final int DOGE_SECONDS=180;
    /** Connections kept between rounds; only a round of this monitor uses them. */
    private DogeSources doge;
    java.util.function.Supplier<DogeSources> dogeOpener=()->new DogeSources(dogeOperators(),o->DogeHistory.open(o,DOGE_QUERIES));
    private BchElectrum bchElectrum;
    private volatile Health health;
    private volatile boolean stopping;
    /** Told each round's outcome. Must return at once. */
    private java.util.function.Consumer<Health> afterRound=h->{};
    private long lastBch=Long.MIN_VALUE;
    private boolean bchCurrent;

    Monitor(Settings settings,MonitorStore store,Ledger ledger,Clock clock) throws SQLException {
        this.settings=settings;
        this.store=store;
        this.ledger=ledger;
        this.clock=clock;
        require((ledger!=null)==(settings.mode()==Mode.WATCH),"Wrong monitor binding");
        var totals=store.totals();
        boolean frozen=totals.frozen() || ledger!=null && ledger.status().coverage()==Coverage.FORK;
        health=new Health(settings.mode().name(),false,true,false,frozen?"FROZEN":"STARTING",
                store.last(),totals,store.usage());
    }

    Health health() {
        var h=health;
        long age=now()-h.totals().lastSuccess();
        boolean sampled=h.serving() || h.state().equals("PROVIDERS_OK") || h.state().equals("CATCHING_UP");
        return sampled && (age<0 || age>2L*settings.intervalSeconds()+30)
                ? new Health(h.mode(),false,true,false,"STALE",h.latest(),h.totals(),h.providers()):h;
    }
    long now() { return clock.instant().getEpochSecond(); }

    /** The providers. A conflict is settled over new connections, apart from the round's request limits. */
    final Fetch live=new Fetch() {
        @Override public Chain read(Network network,Head after,Set<String> watches,Trace trace) throws Exception {
            return live(network,after,watches,trace);
        }
        @Override public List<Head> heads(Network network,long from,long to) throws Exception {
            if (network==Network.FCH) return fchHeads(from,to);
            if (network==Network.DOGE) return dogeHeads(doge().pair(now()),from,to);
            var node=BchNode.fromEnvironment(16);
            var actor=new BchCheck.Http(0,16,0);
            if (node!=null) return bchHeads(BchCheck.NODE,node,actor,from,to);
            try (var electrum=BchElectrum.fromEnvironment(20)) {
                if (electrum!=null) return bchHeads(BchCheck.ELECTRUM,electrum,actor,from,to);
            }
            return bchHeads(BchCheck.BOOK,new BchCheck.Http(132,0,0),actor,from,to);
        }
    };

    /**
     * After a hash conflict, asks both sources for the recent blocks and follows a short reorganization
     * that touched no payment. Returns true if only the operator can settle it.
     */
    private boolean settle(Fetch sources,Network n,Tips start,Trace trace) throws SQLException {
        if (ledger==null || !"HASH_CONFLICT".equals(trace.issue)) return false;
        Head tip=start.get(n);
        List<Head> now;
        try {
            now=sources.heads(n,Math.max(ledger.config().start().get(n).height(),tip.height()-maxRollback(n)),tip.height());
        } catch (Exception e) {
            return false; // The sources differ or one is down: the conflict stands and the round pauses.
        }
        try {
            trace.rolledBack=ledger.rollback(n,now);
            if (trace.rolledBack!=null) trace.issue="REORGANIZED";
            return false;
        } catch (Fork e) { return true; }
    }

    private Chain live(Network network,Head after,Set<String> watches,Trace trace) throws Exception {
        if (network==Network.FCH) return fch(pool,after,watches,trace);
        if (network==Network.DOGE) {
            return doge().read(pool,after,watches,trace,now());
        }
        // The first BCH source: the hall's own node if BCHN_RPC_COOKIE is set, else public Electrum
        // servers if ELECTRUM_SERVERS is set, else BCHBlockExplorer.
        var node=BchNode.fromEnvironment(40);
        if (node==null && bchElectrum==null) bchElectrum=BchElectrum.fromEnvironment(120);
        var electrum=node==null?bchElectrum:null;
        if (electrum!=null) electrum.round();
        boolean read=false;
        try {
            if (node!=null) return bch(pool,after,watches,trace,BchCheck.NODE,node,
                    new BchCheck.Http(0,16,0),new BchCheck.Http(0,0,12));
            if (electrum!=null) {
                var out=bch(pool,after,watches,trace,BchCheck.ELECTRUM,electrum,new BchCheck.Http(0,16,0),new BchCheck.Http(0,0,12));
                read=true;
                return out;
            }
            return bch(pool,after,watches,trace,new BchCheck.Http(16,0,0),new BchCheck.Http(0,16,0),
                    new BchCheck.Http(0,0,12));
        } finally { if (electrum!=null && !read) electrum.close(); }
    }
    /** Its own lock: a round holds this monitor's while its reading threads come here. */
    private DogeSources doge() {
        synchronized (pool) {
            if (doge==null) doge=dogeOpener.get();
            return doge;
        }
    }
    private Chain fetch(Fetch source,Network network,Tips start,Trace trace) {
        try {
            Head anchor=start==null?null:start.get(network);
            var out=source.read(network,anchor,ledger==null?Set.of():ledger.config().watches(network).keySet(),trace);
            Objects.requireNonNull(out.common());
            if (anchor!=null) {
                out.window().verify(anchor);
                require(out.window().tip().height()<=out.common().height(),"Outside observed history");
            }
            return out;
        } catch (Fork | Conflict | BlockConflict e) { trace.issue="HASH_CONFLICT"; }
        catch (Behind e) { trace.issue="BEHIND_CHECKPOINT"; }
        catch (Lag e) { trace.issue="PROVIDER_LAG"; }
        catch (Exception e) { trace.issue=trace.failureCode!=null?trace.failureCode:"READ_FAILED_"+e.getClass().getSimpleName(); }
        return null;
    }

    static long delay(int interval,int failures) {
        return Math.min(1800L,(long)interval << Math.min(failures,5));
    }
    /** The two network tasks are joined before the only ledger write. No overlapping rounds. */
    synchronized Health poll(Fetch sources) throws Exception {
        var previous=health.totals();
        if (stopping || health.state().equals("FROZEN") || now()<previous.retryAfter()) return health();
        Tips start=ledger==null?null:ledger.status().tips();
        // The pair's other chain. Provider checks without a watched pair still sample BCH.
        Network quote=start==null?Network.BCH:start.quote();
        Trace left=new Trace(), right=new Trace();
        long started=now(), nanos=System.nanoTime();
        // A quiet BCH round costs no provider request: its checkpoint stands as an empty window.
        int every=quote==Network.DOGE?Math.max(DOGE_SECONDS,settings.bchIntervalSeconds()):settings.bchIntervalSeconds();
        boolean bchDue=start==null || !bchCurrent || lastBch==Long.MIN_VALUE
                || started-lastBch>=every-30;
        var a=pool.submit(()->fetch(sources,Network.FCH,start,left));
        var b=bchDue?pool.submit(()->fetch(sources,quote,start,right)):null;
        Chain fch=a.get(), bch;
        if (b!=null) bch=b.get();
        else {
            right.verification="NOT_DUE";
            Head at=start.get(quote);
            bch=new Chain(at,new Window(at,at,List.of()));
        }
        if (stopping) return health();
        String result;
        // Suppress the mobile feed while a new checkpoint is being published.
        if (ledger!=null) health=new Health("WATCH",false,true,false,"COMMITTING",health.latest(),previous,health.providers());
        boolean freeze=settle(sources,Network.FCH,start,left) | settle(sources,quote,start,right);
        boolean conflict="HASH_CONFLICT".equals(left.issue) || "HASH_CONFLICT".equals(right.issue);
        boolean ok=fch!=null && bch!=null;
        int conflicts=conflict?previous.conflictRounds()+1:ok?0:previous.conflictRounds();
        freeze|=conflicts>=CONFLICT_ROUNDS;
        if (bch==null) bchCurrent=false;
        if (fch==null || bch==null) {
            if (ledger!=null) ledger.fail(freeze);
            result=freeze?"FROZEN":"PAUSED";
        } else if (ledger==null) result="PROVIDERS_OK";
        else {
            try {
                ledger.commit(start,fch.window(),bch.window());
                var tips=ledger.status().tips();
                result=tips.equals(Tips.of(fch.common(),quote,bch.common()))?"CURRENT":"CATCHING_UP";
                if (bchDue) {
                    lastBch=started;
                    bchCurrent=tips.get(quote).equals(bch.common());
                }
            } catch (IllegalArgumentException | ArithmeticException | Fork e) {
                ledger.fail(true);
                freeze=true;
                result="FROZEN";
            }
        }
        ok&=!freeze;
        int failed=ok?0:previous.consecutiveFailures()+1;
        boolean disagree=freeze || conflict || left.gap!=null && left.gap>0 || right.gap!=null && right.gap>0;
        long finished=now();
        var totals=new Totals(previous.rounds()+1,previous.failures()+(ok?0:1),
                previous.conflicts()+(freeze || conflict?1:0),previous.disagreements()+(disagree?1:0),
                ok?finished:previous.lastSuccess(),failed,freeze?0:finished+delay(settings.intervalSeconds(),failed),freeze,conflicts);
        var record=new Round(started,finished,TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-nanos),
                result,left,quote==Network.BCH?right:null,ledger==null?null:ledger.status(),totals.retryAfter(),
                quote==Network.DOGE?right:null);
        store.save(totals,record);
        health=new Health(settings.mode().name(),false,true,result.equals("CURRENT"),result,
                JSON.toJsonTree(record).getAsJsonObject(),totals,store.usage());
        return health();
    }

    static Settings readSettings(Path dir) throws Exception {
        var json=AuditArchive.read(dir.resolve("monitor.json"),JsonObject.class);
        boolean bch=json.has("bchIntervalSeconds");
        require(json.keySet().equals(bch?Set.of("mode","intervalSeconds","bchIntervalSeconds","port")
                        :Set.of("mode","intervalSeconds","port"))
                && json.getAsJsonPrimitive("intervalSeconds").isNumber()
                && (!bch || json.getAsJsonPrimitive("bchIntervalSeconds").isNumber())
                && json.getAsJsonPrimitive("port").isNumber(),"Wrong monitor fields");
        var mode=Mode.valueOf(json.get("mode").getAsString());
        int interval=json.get("intervalSeconds").getAsBigDecimal().intValueExact();
        return new Settings(mode,interval,bch?json.get("bchIntervalSeconds").getAsBigDecimal().intValueExact():interval,
                json.get("port").getAsBigDecimal().intValueExact());
    }
    static Config readWatch(Path dir) throws Exception { return readWatch(dir,"hall.json"); }
    static Config readWatch(Path dir,String name) throws Exception {
        var input=AuditArchive.read(dir.resolve(name),JsonObject.class);
        require(input.keySet().equals(Set.of("hallId","allowedOwners","start","dealers")),"Unexpected hall fields");
        String other=input.getAsJsonObject("start").has("doge")?"doge":"bch";
        require(input.getAsJsonObject("start").keySet().equals(Set.of("fch",other)),"One pair has exactly two starting checkpoints");
        for (var element:input.getAsJsonArray("dealers")) {
            var dealer=element.getAsJsonObject();
            require(dealer.keySet().equals(Set.of("sid","owner","swapHallId","revision","swapBps","hallBps","fch",other))
                    && dealer.getAsJsonPrimitive("swapBps").isNumber()
                    && dealer.getAsJsonPrimitive("hallBps").isNumber(),"Missing dealer fields");
            for (String asset:List.of("fch",other)) {
                var side=dealer.getAsJsonObject(asset);
                Set<String> fields=new HashSet<>(side.keySet());
                if (fields.remove("start")) require(side.get("start").isJsonPrimitive() && side.getAsJsonPrimitive("start").isNumber(),
                        "The start height must be a number");
                if (fields.remove("previous")) {
                    require(side.get("previous").isJsonArray() && !side.getAsJsonArray("previous").isEmpty(),
                            "Previous dealer addresses must be a list");
                    for (var p:side.getAsJsonArray("previous")) {
                        require(p.isJsonObject() && p.getAsJsonObject().keySet().equals(Set.of("dealer","openingDealer","sweptAt"))
                                && p.getAsJsonObject().getAsJsonPrimitive("openingDealer").isNumber()
                                && p.getAsJsonObject().getAsJsonPrimitive("sweptAt").isNumber(),
                                "Missing previous dealer fields");
                    }
                }
                require(fields.equals(Set.of("dealer","vault","recovery","openingDealer","openingVault",
                        "openingRecovery","confirmations","feeRate","minOutput","exposureBps")),
                        "Missing side fields");
                for (String field:List.of("openingDealer","openingVault","openingRecovery","confirmations","feeRate",
                        "minOutput","exposureBps"))
                    require(side.getAsJsonPrimitive(field).isNumber(),"Missing integer balance or terms");
                var block=input.getAsJsonObject("start").getAsJsonObject(asset);
                require(block.keySet().equals(Set.of("height","hash")) && block.getAsJsonPrimitive("height").isNumber(),
                        "Missing starting checkpoint");
            }
        }
        var config=JSON.fromJson(input,Config.class);
        for (Dealer dealer:config.dealers()) require(RegistrationCheck.pairedAddresses(dealer),
                "Watch roles must be paired public addresses on both chains");
        return config;
    }
    /** The pairs one hall watches, by the suffix of their files: hall.json, then hall-doge.json or hall-bch.json. */
    static Map<String,Config> readPairs(Path dir) throws Exception {
        Map<String,Config> out=new LinkedHashMap<>();
        Set<String> pairs=new HashSet<>(), addresses=new HashSet<>();
        for (String suffix:List.of("","-bch","-doge")) {
            String name="hall"+suffix+".json";
            if (!suffix.isEmpty() && !Files.exists(dir.resolve(name))) continue;
            Config c=readWatch(dir,name);
            require(suffix.isEmpty() || suffix.equals("-"+c.quote().key()),name+" holds another pair");
            require(pairs.add(c.pair()),"Two files for the pair "+c.pair());
            require(out.isEmpty() || out.get("").hallId().equals(c.hallId()),"The pairs name different halls");
            // Each dealer has keys of its own, so an address can't belong to two pairs.
            for (String a:c.watches(Network.FCH).keySet()) require(addresses.add(a),"Two pairs watch the address "+a);
            out.put(suffix,c);
        }
        return out;
    }

    /** One pair's monitor with its own ledger, statistics and loopback port. A pair that stops leaves the others running. */
    record Pair(String suffix,Config config,Ledger ledger,MonitorStore store,Monitor monitor,FeeBook fees) {
        SwapComponent.Pair service(HallHttp http) {
            return new SwapComponent.Pair(config,http,http::deliverFrom,()->monitor.health().serving());
        }
    }

    static void start(Path config,Path data,boolean once) throws Exception {
        Settings settings=readSettings(config);
        Files.createDirectories(data);
        boolean success=true;
        try (var file=FileChannel.open(data.resolve("monitor.lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE);
             var lock=file.tryLock()) {
            require(lock!=null,"Another monitor owns this data directory");
            if (settings.mode()==Mode.PROVIDERS) {
                try (var store=new MonitorStore(data.resolve("providers-metrics.db"),binding(settings,null));
                     var monitor=new Monitor(settings,store,null,Clock.systemUTC())) {
                    var one=new Pair("",null,null,store,monitor,null);
                    if (once) success=once(one);
                    else loop(settings,List.of(one),Map.of(),config,data);
                }
            } else {
                List<Pair> pairs=new ArrayList<>();
                try {
                    var configs=readPairs(config);
                    var tokens=tokens(configs.values());
                    for (var c:configs.entrySet()) pairs.add(open(settings,c.getKey(),c.getValue(),data));
                    if (once) for (Pair p:pairs) success&=once(p);
                    else loop(settings,pairs,tokens,config,data);
                } finally {
                    for (Pair p:pairs) { p.monitor().close(); p.fees().close(); p.ledger().close(); p.store().close(); }
                }
            }
        }
        if (!success) System.exit(1);
    }
    private static String binding(Settings settings,Config watch) {
        return digest("monitor/1|"+settings.mode()+"|"+JSON.toJson(watch));
    }
    private static Pair open(Settings settings,String suffix,Config watch,Path data) throws Exception {
        Path ledgerPath=data.resolve("watch"+suffix+".db"), statsPath=data.resolve("watch"+suffix+"-metrics.db");
        require(Files.exists(ledgerPath)==Files.exists(statsPath),"Incomplete monitor database set. Preserve it for review.");
        var store=new MonitorStore(statsPath,binding(settings,watch));
        Ledger db=null;
        try {
            db=new Ledger(ledgerPath,watch,true);
            var fees=new FeeBook(data.resolve("fees"+suffix+".db"),db,FeeSource::new,2L*settings.intervalSeconds()+30);
            return new Pair(suffix,watch,db,store,new Monitor(settings,store,db,Clock.systemUTC()),fees);
        } catch (Exception e) {
            if (db!=null) db.close();
            store.close();
            throw e;
        }
    }
    /** The dealer token of the older HTTP deliveries, for one dealer of one pair. */
    static Map<String,String> tokens(Collection<Config> watches) {
        return tokens(watches,System.getenv("SWAPHALL_DEALER_TOKEN"),System.getenv("SWAPHALL_DEALER_SID"));
    }
    static Map<String,String> tokens(Collection<Config> watches,String token,String sid) {
        if (token==null) return Map.of();
        List<String> sids=watches.stream().flatMap(c->c.dealers().stream()).map(Dealer::sid).toList();
        if (sid==null && sids.size()==1) sid=sids.get(0);
        require(sid!=null && sids.contains(sid),"SWAPHALL_DEALER_TOKEN is for one dealer: set SWAPHALL_DEALER_SID to its SID, or remove the token");
        return Map.of(sid,token);
    }
    private static boolean once(Pair p) throws Exception {
        var status=p.monitor().poll(p.monitor().live);
        System.out.println(JSON.toJson(status));
        return Set.of("PROVIDERS_OK","CURRENT","CATCHING_UP").contains(status.state());
    }

    /**
     * Dealer deliveries over FUDP, when SWAPHALL_FUDP_PORT and SWAPHALL_HALL_KEY_FILE are set and
     * the relay is on. The key file holds the hall key as 64 hex digits, readable by its owner only.
     * It identifies the hall, and callers' top-ups and hall fees are paid to its address.
     */
    private static AutoCloseable fudpDelivery(List<Pair> pairs,List<HallHttp> https,Path data) throws Exception {
        String port=System.getenv("SWAPHALL_FUDP_PORT"), file=System.getenv("SWAPHALL_HALL_KEY_FILE");
        if (port==null && file==null) {
            require(pairs.size()==1,"A second pair is served over FUDP only: set SWAPHALL_FUDP_PORT and SWAPHALL_HALL_KEY_FILE");
            return null;
        }
        require(port!=null && file!=null && "on".equals(System.getenv("SWAPHALL_RELAY")),
                "FUDP delivery needs SWAPHALL_FUDP_PORT, SWAPHALL_HALL_KEY_FILE and SWAPHALL_RELAY=on");
        byte[] key=hallKey(file);
        String price=System.getenv("SWAPHALL_FAPI_PRICE_PER_KB");
        Pair first=pairs.get(0);
        if (price!=null) {
            // The hall as a light FAPI server (SWAP_HALL@No1_NrC7) on the same node and key, which also
            // keeps answering the dealer's older swaphall.delivery and swaphall.status services.
            List<SwapComponent.Pair> services=new ArrayList<>();
            for (int i=0;i<pairs.size();i++) services.add(pairs.get(i).service(https.get(i)));
            Ledger ledger=first.ledger();
            var fapi=new HallFapi(services,key,Integer.parseInt(port),data.resolve("fapi"),price,
                    ()->{ synchronized (ledger) {
                        try { return ledger.status().tips().fch().height(); }
                        catch (java.sql.SQLException e) { throw new IllegalStateException(e); } } },HallFapi.UPSTREAM);
            fapi.start();
            System.out.println("FAPI SWAP_HALL service for "+fapi.fid()+" on UDP port "+port+", "+price+" FCH per KB, "
                    +String.join(" and ",pairs.stream().map(p->p.config().pair()).toList()));
            return fapi;
        }
        require(pairs.size()==1,"A second pair needs the FAPI service: set SWAPHALL_FAPI_PRICE_PER_KB");
        var fudp=new FudpDelivery(first.config(),key,Integer.parseInt(port),data.resolve("fudp"),
                https.get(0)::deliverFrom,()->first.monitor().health().serving());
        fudp.start();
        System.out.println("FUDP deliveries for "+fudp.fid()+" on UDP port "+port);
        return fudp;
    }
    private static byte[] hallKey(String file) throws Exception {
        Path keyFile=Path.of(file);
        var perms=Files.getPosixFilePermissions(keyFile);
        require(perms.stream().noneMatch(x->x.name().startsWith("GROUP")||x.name().startsWith("OTHERS")),
                "The hall key file must be readable by its owner only");
        String hex=Files.readString(keyFile).trim();
        require(hex.matches("[0-9a-f]{64}"),"The hall key file must hold 64 lowercase hex digits");
        // FUDP keeps the array it is given for the node's lifetime, so it gets its own.
        return java.util.HexFormat.of().parseHex(hex);
    }

    /** The rounds of one pair until shutdown. A frozen pair waits for the operator. */
    private void rounds(CountDownLatch shutdown) throws Exception {
        while (!stopping) {
            var status=poll(live);
            System.out.println(JSON.toJson(status));
            afterRound.accept(status);
            if (status.state().equals("FROZEN")) { shutdown.await(); return; }
            long wait=Math.max(1,status.totals().retryAfter()-now());
            if (shutdown.await(wait,TimeUnit.SECONDS)) return;
        }
    }

    private static void loop(Settings settings,List<Pair> pairs,Map<String,String> tokens,Path config,Path data) throws Exception {
        CountDownLatch shutdown=new CountDownLatch(1), done=new CountDownLatch(1);
        Thread hook=new Thread(()->{
            for (Pair p:pairs) p.monitor().stopping=true;
            shutdown.countDown();
            try { done.await(25,TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        });
        List<HallHttp> https=new ArrayList<>();
        AutoCloseable fudp=null;
        try {
            Runtime.getRuntime().addShutdownHook(hook);
            boolean relay="on".equals(System.getenv("SWAPHALL_RELAY"));
            for (int i=0;i<pairs.size();i++) {
                Pair p=pairs.get(i);
                Map<String,String> own=new HashMap<>(tokens);
                if (p.config()!=null) own.keySet().retainAll(p.config().dealers().stream().map(Dealer::sid).toList());
                var http=new HallHttp(p.ledger(),settings.port()+i,own,Clock.systemUTC(),p.monitor()::health);
                https.add(http);
                if (p.fees()!=null) {
                    http.withFees(p.fees());
                    p.monitor().afterRound=fees(p,p.monitor()::now);
                }
                if (relay) {
                    String servers=System.getenv("ELECTRUM_SERVERS");
                    // BCH is broadcast through Electrum only: without it, the first BCH payout would fail.
                    require(p.config()==null || p.config().quote()!=Network.BCH || servers!=null && !servers.isBlank(),
                            "SWAPHALL_RELAY=on needs ELECTRUM_SERVERS (for example, default)");
                    http.enableRelay(Monitor::broadcast,data.resolve("relays"+p.suffix()+".jsonl"));
                }
            }
            money(pairs,https,config,data,shutdown);
            fudp=fudpDelivery(pairs,https,data);
            List<Thread> threads=new ArrayList<>();
            List<Exception> failures=Collections.synchronizedList(new ArrayList<>());
            for (int i=0;i<pairs.size();i++) {
                Pair p=pairs.get(i);
                https.get(i).start();
                System.out.println("Read-only "+settings.mode()+(p.config()==null?"":" "+p.config().pair())
                        +" at http://127.0.0.1:"+https.get(i).port()+"/monitor");
                var t=new Thread(()->{
                    try { p.monitor().rounds(shutdown); }
                    catch (Exception e) {
                        failures.add(e);
                        p.monitor().stopped();
                        System.err.println("Stopped"+(p.config()==null?"":" "+p.config().pair())+" ("+e.getClass().getSimpleName()
                                +"). Any other pair goes on. Restart the service after checking");
                    }
                },"swaphall-rounds"+p.suffix());
                threads.add(t);
                t.start();
            }
            for (Thread t:threads) t.join();
            // Every pair stopped on its own: let the service manager start the hall again.
            if (failures.size()==pairs.size()) throw failures.get(0);
        } finally {
            if (fudp!=null) fudp.close();
            for (var http:https) http.close();
            done.countDown();
            try { Runtime.getRuntime().removeShutdownHook(hook); } catch (IllegalStateException ignored) {}
        }
    }
    static Set<Network> networks(Collection<Config> watches) {
        Set<Network> out=EnumSet.noneOf(Network.class);
        for (var c:watches) out.addAll(c.networks());
        return out;
    }
    /** The hall's own payments in a thread of their own, if the operator wrote payments.json. */
    private static void money(List<Pair> pairs,List<HallHttp> https,Path dir,Path data,CountDownLatch shutdown) throws Exception {
        List<Config> configs=pairs.stream().map(Pair::config).filter(Objects::nonNull).toList();
        var settings=configs.isEmpty()?null:HallMoney.read(dir,networks(configs));
        if (settings==null) return;
        String file=System.getenv("SWAPHALL_HALL_KEY_FILE"), servers=System.getenv("ELECTRUM_SERVERS");
        require(file!=null,"config/payments.json needs SWAPHALL_HALL_KEY_FILE");
        require(!settings.owner().containsKey(Network.BCH) || servers!=null && !servers.isBlank(),"Paying the owner in BCH needs ELECTRUM_SERVERS");
        byte[] key=hallKey(file);
        String fid=core.crypto.KeyTools.pubkeyToFchAddr(java.util.HexFormat.of().formatHex(core.crypto.KeyTools.prikeyToPubkey(key)));
        Map<String,RawTx> known=new ConcurrentHashMap<>();
        var money=new HallMoney(settings,configs,key,data,()->new HallMoneySource(fid,key,known),n->{
            for (Pair p:pairs) if (p.config().networks().contains(n) && p.monitor().health().serving()) synchronized (p.ledger()) {
                try { return p.ledger().status().tips().get(n).height(); }
                catch (SQLException e) { return null; }
            }
            return null;
        });
        ReadSession.account=money;
        for (var http:https) http.withMoney(money::status);
        System.out.println("The hall's own payments are on, from "+money.fid());
        var t=new Thread(()->{
            List<String> told=List.of();
            try {
                // The first rounds come first.
                for (int wait=60;!shutdown.await(wait,TimeUnit.SECONDS);wait=600) {
                    try {
                        var wrong=money.step(Instant.now().getEpochSecond());
                        if (!wrong.equals(told)) wrong.forEach(System.err::println);
                        told=wrong;
                    } catch (Exception e) { System.err.println("The hall's own payments were not looked at ("+e.getClass().getSimpleName()+")"); }
                }
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        },"swaphall-money");
        t.setDaemon(true);
        t.start();
    }
    /** Counts the fees beside the rounds: a slow source there must not delay a scan or a payout. */
    static java.util.function.Consumer<Health> fees(Pair p,java.util.function.LongSupplier now) {
        var busy=new java.util.concurrent.atomic.AtomicBoolean();
        return health->{
            if (health.state().equals("FROZEN")) {
                try { p.fees().froze(now.getAsLong()); }
                catch (Exception e) { System.err.println("The freeze of "+p.config().pair()+" was not noted for the fees ("+e.getClass().getSimpleName()+")"); }
            }
            if (!health.serving() || !busy.compareAndSet(false,true)) return;
            var t=new Thread(()->{
                try { p.fees().update(true,now.getAsLong()); }
                catch (Exception e) {
                    if (!p.monitor().stopping) System.err.println("Fees of "+p.config().pair()+" not read in full ("+e.getClass().getSimpleName()+"). No dealer becomes overdue meanwhile");
                } finally { busy.set(false); }
            },"swaphall-fees"+p.suffix());
            t.setDaemon(true);
            t.start();
        };
    }
    private void stopped() {
        var h=health;
        health=new Health(h.mode(),false,true,false,"STOPPED",h.latest(),h.totals(),h.providers());
    }

    /** FCH through either pinned FAPI server, BCH and DOGE through their Electrum servers. */
    static String broadcast(Network network, String raw) throws Exception {
        if (network==Network.DOGE) {
            var all=dogeOperators().stream().map(o->DogeHistory.open(o,8)).toList();
            try { return DogeHistory.broadcast(all,raw); }
            finally { all.forEach(BchElectrum::close); }
        }
        if (network==Network.BCH) {
            try (BchElectrum electrum=BchElectrum.fromEnvironment(4)) {
                require(electrum!=null,"No Electrum servers configured");
                return electrum.broadcast(raw);
            }
        }
        Exception last=null;
        try (ReadSession session=new ReadSession()) {
            for (String host:new TreeSet<>(ReadSession.FAPI.keySet())) {
                try {
                    String id=session.registry("fudp://"+host+":8500").broadcastTx(raw);
                    if (id!=null && id.matches("[0-9a-f]{64}")) return id;
                    String said=id==null?"no answer":id.replaceAll("[^\\x20-\\x7e]+"," ").strip();
                    last=new java.io.IOException(host+": "+said.substring(0,Math.min(200,said.length())));
                } catch (Exception e) { last=e; }
            }
        }
        throw last!=null?last:new java.io.IOException("No FAPI server accepted the transaction");
    }
    @Override public void close() {
        pool.shutdownNow();
        if (doge!=null) doge.close();
        if (bchElectrum!=null) bchElectrum.close();
    }
}
