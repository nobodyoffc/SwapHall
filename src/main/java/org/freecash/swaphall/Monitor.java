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

/** Continuous public monitoring. No wallet, credentials for signing, relay or provider recharge. */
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
    record Round(long startedAt,long finishedAt,long elapsedMs,String result,Trace fch,Trace bch,
                 Status checkpoint,long retryAfter) {}
    record Health(String mode,boolean tradingEnabled,boolean readOnly,boolean serving,
                  String state,JsonObject latest,Totals totals,Map<String,Usage> providers) {}
    interface Fetch {
        Chain read(Network network,Head after,Set<String> watches,Trace trace) throws Exception;
        /** The blocks from..to both sources now agree on, to settle a hash conflict. */
        default List<Head> heads(Network network,long from,long to) throws Exception {
            throw new java.io.IOException("No block lookup");
        }
    }
    /** The deepest reorganization followed without the operator: each chain's own reorganization protection. */
    static int maxRollback(Network n) { return n==Network.FCH?30:10; }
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
    private volatile Health health;
    private volatile boolean stopping;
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
        // The first BCH source: the hall's own node if BCHN_RPC_COOKIE is set, else public Electrum
        // servers if ELECTRUM_SERVERS is set, else BCHBlockExplorer.
        var node=BchNode.fromEnvironment(40);
        var electrum=node==null?BchElectrum.fromEnvironment(60):null;
        try {
            if (node!=null) return bch(pool,after,watches,trace,BchCheck.NODE,node,
                    new BchCheck.Http(0,16,0),new BchCheck.Http(0,0,12));
            if (electrum!=null) return bch(pool,after,watches,trace,BchCheck.ELECTRUM,electrum,
                    new BchCheck.Http(0,16,0),new BchCheck.Http(0,0,12));
            return bch(pool,after,watches,trace,new BchCheck.Http(16,0,0),new BchCheck.Http(0,16,0),
                    new BchCheck.Http(0,0,12));
        } finally { if (electrum!=null) electrum.close(); }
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
        Trace left=new Trace(), right=new Trace();
        long started=now(), nanos=System.nanoTime();
        // A quiet BCH round costs no provider request: its checkpoint stands as an empty window.
        boolean bchDue=start==null || !bchCurrent || lastBch==Long.MIN_VALUE
                || started-lastBch>=settings.bchIntervalSeconds()-30;
        var a=pool.submit(()->fetch(sources,Network.FCH,start,left));
        var b=bchDue?pool.submit(()->fetch(sources,Network.BCH,start,right)):null;
        Chain fch=a.get(), bch;
        if (b!=null) bch=b.get();
        else {
            right.verification="NOT_DUE";
            Head at=start.bch();
            bch=new Chain(at,new Window(at,at,List.of()));
        }
        if (stopping) return health();
        String result;
        // Suppress the mobile feed while a new checkpoint is being published.
        if (ledger!=null) health=new Health("WATCH",false,true,false,"COMMITTING",health.latest(),previous,health.providers());
        boolean freeze=settle(sources,Network.FCH,start,left) | settle(sources,Network.BCH,start,right);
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
                result=tips.equals(new Tips(fch.common(),bch.common()))?"CURRENT":"CATCHING_UP";
                if (bchDue) {
                    lastBch=started;
                    bchCurrent=tips.bch().equals(bch.common());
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
                result,left,right,ledger==null?null:ledger.status(),totals.retryAfter());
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
    static Config readWatch(Path dir) throws Exception {
        var input=AuditArchive.read(dir.resolve("hall.json"),JsonObject.class);
        require(input.keySet().equals(Set.of("hallId","allowedOwners","start","dealers")),"Unexpected hall fields");
        for (var element:input.getAsJsonArray("dealers")) {
            var dealer=element.getAsJsonObject();
            require(dealer.keySet().equals(Set.of("sid","owner","swapHallId","revision","swapBps","hallBps","fch","bch"))
                    && dealer.getAsJsonPrimitive("swapBps").isNumber()
                    && dealer.getAsJsonPrimitive("hallBps").isNumber(),"Missing dealer fields");
            for (String asset:List.of("fch","bch")) {
                var side=dealer.getAsJsonObject(asset);
                Set<String> fields=new HashSet<>(side.keySet());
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
                "Watch roles must be paired public FCH and BCH addresses");
        return config;
    }
    static void start(Path config,Path data,boolean once) throws Exception {
        Settings settings=readSettings(config);
        Config watch=settings.mode()==Mode.WATCH?readWatch(config):null;
        Files.createDirectories(data);
        String name=watch==null?"providers":"watch";
        String binding=digest("monitor/1|"+settings.mode()+"|"+JSON.toJson(watch));
        Map<String,String> tokens=Map.of();
        String token=System.getenv("SWAPHALL_DEALER_TOKEN");
        if (watch!=null && token!=null) {
            String sid=System.getenv("SWAPHALL_DEALER_SID");
            if (sid==null && watch.dealers().size()==1) sid=watch.dealers().get(0).sid();
            require(sid!=null,"Choose a dealer SID");
            watch.dealer(sid);
            tokens=Map.of(sid,token);
        }
        boolean success=true;
        try (var file=FileChannel.open(data.resolve("monitor.lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE);
             var lock=file.tryLock()) {
            require(lock!=null,"Another monitor owns this data directory");
            Path ledgerPath=data.resolve("watch.db");
            Path statsPath=data.resolve(name+"-metrics.db");
            if (watch!=null) require(Files.exists(ledgerPath)==Files.exists(statsPath),
                    "Incomplete monitor database set. Preserve it for review.");
            try (var store=new MonitorStore(statsPath,binding);
                 var db=watch==null?null:new Ledger(ledgerPath,watch,true);
                 var monitor=new Monitor(settings,store,db,Clock.systemUTC())) {
                if (once) {
                    var status=monitor.poll(monitor.live);
                    System.out.println(JSON.toJson(status));
                    success=Set.of("PROVIDERS_OK","CURRENT","CATCHING_UP").contains(status.state());
                } else monitor.loop(tokens,data);
            }
        }
        if (!success) System.exit(1);
    }

    /**
     * Dealer deliveries over FUDP, when SWAPHALL_FUDP_PORT and SWAPHALL_HALL_KEY_FILE are set and
     * the relay is on. The key file holds the hall key as 64 hex digits, readable by its owner only.
     * The hall key holds no funds: it only identifies the hall to its dealers.
     */
    private AutoCloseable fudpDelivery(HallHttp http,Path data) throws Exception {
        String port=System.getenv("SWAPHALL_FUDP_PORT"), file=System.getenv("SWAPHALL_HALL_KEY_FILE");
        if (port==null && file==null) return null;
        require(port!=null && file!=null && "on".equals(System.getenv("SWAPHALL_RELAY")),
                "FUDP delivery needs SWAPHALL_FUDP_PORT, SWAPHALL_HALL_KEY_FILE and SWAPHALL_RELAY=on");
        Path keyFile=Path.of(file);
        var perms=Files.getPosixFilePermissions(keyFile);
        require(perms.stream().noneMatch(x->x.name().startsWith("GROUP")||x.name().startsWith("OTHERS")),
                "The hall key file must be readable by its owner only");
        String hex=Files.readString(keyFile).trim();
        require(hex.matches("[0-9a-f]{64}"),"The hall key file must hold 64 lowercase hex digits");
        // FUDP keeps the array it is given for the node's lifetime, so it gets its own.
        String price=System.getenv("SWAPHALL_FAPI_PRICE_PER_KB");
        if (price!=null) {
            // The hall as a light FAPI server (SWAP_HALL@No1_NrC7) on the same node and key, which also
            // keeps answering the dealer's older swaphall.delivery and swaphall.status services.
            var fapi=new HallFapi(ledger.config(),java.util.HexFormat.of().parseHex(hex),Integer.parseInt(port),
                    data.resolve("fapi"),http,http::deliverFrom,()->health().serving(),price,
                    ()->{ synchronized (ledger) {
                        try { return ledger.status().tips().fch().height(); }
                        catch (java.sql.SQLException e) { throw new IllegalStateException(e); } } },HallFapi.UPSTREAM);
            fapi.start();
            System.out.println("FAPI SWAP_HALL service for "+fapi.fid()+" on UDP port "+port+", "+price+" FCH per KB");
            return fapi;
        }
        var fudp=new FudpDelivery(ledger.config(),java.util.HexFormat.of().parseHex(hex),Integer.parseInt(port),
                data.resolve("fudp"),http::deliverFrom,()->health().serving());
        fudp.start();
        System.out.println("FUDP deliveries for "+fudp.fid()+" on UDP port "+port);
        return fudp;
    }

    private void loop(Map<String,String> tokens,Path data) throws Exception {
        CountDownLatch shutdown=new CountDownLatch(1), done=new CountDownLatch(1);
        Thread hook=new Thread(()->{
            stopping=true;
            shutdown.countDown();
            try { done.await(25,TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        });
        try (var http=new HallHttp(ledger,settings.port(),tokens,Clock.systemUTC(),this::health)) {
            Runtime.getRuntime().addShutdownHook(hook);
            boolean relay="on".equals(System.getenv("SWAPHALL_RELAY"));
            String servers=System.getenv("ELECTRUM_SERVERS");
            // BCH is broadcast through Electrum only: without it, the first BCH payout would fail.
            require(!relay || servers!=null && !servers.isBlank(),"SWAPHALL_RELAY=on needs ELECTRUM_SERVERS (for example, default)");
            if (relay)
                http.enableRelay(Monitor::broadcast,data.resolve("relays.jsonl"));
            AutoCloseable fudp=fudpDelivery(http,data);
            http.start();
            System.out.println("Read-only "+settings.mode()+" at http://127.0.0.1:"+http.port()+"/monitor");
            while (!stopping) {
                var status=poll(live);
                System.out.println(JSON.toJson(status));
                if (status.state().equals("FROZEN")) { shutdown.await(); break; }
                long wait=Math.max(1,status.totals().retryAfter()-now());
                shutdown.await(wait,TimeUnit.SECONDS);
            }
            if (fudp!=null) fudp.close();
        } finally {
            done.countDown();
            try { Runtime.getRuntime().removeShutdownHook(hook); } catch (IllegalStateException ignored) {}
        }
    }

    /** FCH through either pinned FAPI server, BCH through the configured Electrum servers. */
    static String broadcast(Network network, String raw) throws Exception {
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
                } catch (Exception e) { last=e; }
            }
        }
        throw last!=null?last:new java.io.IOException("No FAPI server accepted the transaction");
    }
    @Override public void close() { pool.shutdownNow(); }
}
