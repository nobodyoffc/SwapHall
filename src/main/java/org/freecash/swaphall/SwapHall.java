package org.freecash.swaphall;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.*;

import static org.freecash.swaphall.Model.*;

/** Local captures by default. The explicit live check cannot write orders or submit transactions. */
public final class SwapHall {
    private SwapHall() {}

    public static void main(String[] args) throws Exception {
        if (System.getProperty("logback.configurationFile") == null)
            System.setProperty("logback.configurationFile","swaphall-logback.xml");
        if (args.length>0 && "--report".equals(args[0])) {
            ProviderReport.main(java.util.Arrays.copyOfRange(args,1,args.length));
            return;
        }
        if (args.length==2 && "--check-monitor".equals(args[0])) {
            var dir=Path.of(args[1]);
            var settings=Monitor.readSettings(dir);
            String pairs="";
            if (settings.mode()==Monitor.Mode.WATCH) {
                var watches=Monitor.readPairs(dir).values();
                Monitor.tokens(watches);
                for (var c:watches) pairs+=" "+c.pair();
                if (HallMoney.read(dir,Monitor.networks(watches))!=null) pairs+=", with the hall's own payments";
            }
            System.out.println("Read-only configuration valid for "+settings.mode()+pairs+" on 127.0.0.1:"+settings.port());
            return;
        }
        if (args.length==3 && ("--monitor".equals(args[0]) || "--monitor-once".equals(args[0]))) {
            Monitor.start(Path.of(args[1]),Path.of(args[2]),args[0].equals("--monitor-once"));
            return;
        }
        if (args.length==2 && "--new-hall-key".equals(args[0])) {
            Setup.newKey(Path.of(args[1]));
            return;
        }
        if ((args.length==4 || args.length==6) && "--setup".equals(args[0])) {
            try { Setup.run(args); }
            catch (Exception e) {
                System.err.println("Nothing usable was prepared: "+(e.getMessage()==null?e.toString():e.getMessage()));
                System.exit(1);
            }
            System.exit(0);
        }
        if (args.length==2 && "--check-hall".equals(args[0]))
            System.exit(Setup.check(args[1])?0:1);
        if (args.length==5 && "--chain-view".equals(args[0])) {
            ChainView.run(args);
            return;
        }
        if ((args.length==4 || args.length==5) && "--audit".equals(args[0])) {
            EvidenceAudit.run(args);
            return;
        }
        if (args.length==3 && "--registration".equals(args[0])) {
            // Read-only: each watched dealer's current FEIP5 service and FEIP6 master on both pinned servers.
            Config config=JSON.fromJson(Files.readString(Path.of(args[1]).resolve("hall.json")),Config.class);
            boolean match=true;
            try (ReadSession session=new ReadSession()) {
                for (String host:new java.util.TreeSet<>(ReadSession.FAPI.keySet())) {
                    String url="fudp://"+host+":8500";
                    for (var r:RegistrationCheck.review(config,args[2],()->{
                        try { return session.registry(url); } catch (java.io.IOException e) { return null; } })) {
                        System.out.println(host+" "+r.sid()+" "+r.result());
                        match&=r.result()==RegistrationCheck.Result.CURRENT_FIELDS_MATCH;
                    }
                }
            }
            if (!match) System.exit(1);
            return;
        }
        if (args.length == 1 && "--live-check".equals(args[0])) {
            java.util.Map<String,Object> results = new java.util.LinkedHashMap<>();
            results.put("tradingEnabled",false);
            results.put("mode","READ_ONLY_SAMPLE");
            boolean success=true;
            try { results.put("fch", FchCheck.live()); }
            catch (Exception e) { success=false; results.put("fchError",summary(e)); }
            try { results.put("bch", BchCheck.live()); }
            catch (Exception e) { success=false; results.put("bchError",summary(e)); }
            System.out.println(JSON.toJson(results));
            if (!success) System.exit(1);
            return;
        }
        if (args.length==5 && args[0].equals("--observe-once")) {
            Config config=JSON.fromJson(Files.readString(Path.of(args[1]).resolve("hall.json")),Config.class);
            Path path=Path.of(args[2]).toAbsolutePath();
            Files.createDirectories(path.getParent());
            if (!Observation.run(config,path,Long.parseLong(args[3]),Long.parseLong(args[4]))) System.exit(1);
            return;
        }
        boolean replay = args.length > 0 && args[0].equals("--serve-observations");
        if (args.length < 3 || args.length > 4 || !(replay || args[0].equals("--once") || args[0].equals("--serve"))) {
            System.err.println("       java -jar target/swaphall.jar --new-hall-key configDir/hall.key");
            System.err.println("       java -jar target/swaphall.jar --setup configDir HALL_SID DEALER_SID[,DEALER_SID] [FCH_HEIGHT BCH_HEIGHT]");
            System.err.println("       java -jar target/swaphall.jar --check-hall HALL_SID");
            System.err.println("       java -jar target/swaphall.jar --report --help");
            System.err.println("       java -jar target/swaphall.jar --monitor|--monitor-once configDir dataDir");
            System.err.println("       java -jar target/swaphall.jar --serve-observations configDir data/watch.db [port]");
            System.err.println("       java -jar target/swaphall.jar --live-check");
            System.err.println("       java -jar target/swaphall.jar --audit policy.json a.json b.json [8788]");
            System.err.println("       java -jar target/swaphall.jar --observe-once configDir data/watch.db fchThrough bchThrough");
            System.err.println("Usage: java -jar target/swaphall.jar --once|--serve examples data/hall.db [port]");
            System.exit(2);
        }
        Path dir = Path.of(args[1]);
        Path db = Path.of(args[2]).toAbsolutePath();
        Config config = JSON.fromJson(Files.readString(dir.resolve("hall.json")),Config.class);
        if (!replay) Files.createDirectories(db.getParent());
        try (Ledger ledger = replay ? Ledger.replay(db,config) : new Ledger(db,config)) {
            HallScanner scanner = replay ? null : new HallScanner(ledger,
                    new FileSource(dir.resolve("fch.json"),config.start().fch()),
                    new FileSource(dir.resolve(config.quote().key()+".json"),config.start().get(config.quote())));
            Status initial = replay ? ledger.status() : scanner.scan();
            if (args[0].equals("--once")) {
                System.out.println(JSON.toJson(Map.of("status",initial,"dealers",ledger.listings())));
                if (initial.coverage() != Coverage.COMPLETE) throw new IllegalStateException("Incomplete capture");
                return;
            }
            int port = args.length == 4 ? Integer.parseInt(args[3]) : 8787;
            String token = System.getenv("SWAPHALL_DEALER_TOKEN");
            String sid = System.getenv("SWAPHALL_DEALER_SID");
            if (token != null && sid == null) {
                require(config.dealers().size()==1,"Choose the authenticated dealer SID");
                sid=config.dealers().get(0).sid();
            }
            Map<String,String> tokens = token == null ? Map.of() : Map.of(sid,token);
            serve(ledger,scanner,port,tokens);
        }
    }

    private static String summary(Exception e) {
        String type=e.getClass().getSimpleName();
        return e instanceof IllegalArgumentException || e instanceof java.io.IOException
                ? type+" "+e.getMessage() : type;
    }

    private static void serve(Ledger ledger, HallScanner scanner, int port, Map<String,String> tokens)
            throws Exception {
        try (HallHttp http = new HallHttp(ledger,port,tokens)) {
            ScheduledExecutorService scans = Executors.newSingleThreadScheduledExecutor();
            CountDownLatch stopped = new CountDownLatch(1);
            CountDownLatch closed = new CountDownLatch(1);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                stopped.countDown();
                try { closed.await(5,TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }));
            try {
                http.start();
                System.out.println("SwapHall " + (ledger.isReplay() ? "historical replay" : "capture")
                        + " at http://127.0.0.1:" + http.port()
                        + " | trading disabled | dealer feed " + (tokens.isEmpty() ? "disabled" : "authenticated"));
                if (scanner != null) scans.scheduleWithFixedDelay(() -> {
                    try { scanner.scan(); }
                    catch (Exception e) {
                        System.err.println("Database unavailable. Stopping.");
                        stopped.countDown();
                    }
                },5,5,TimeUnit.SECONDS);
                stopped.await();
            } finally {
                scans.shutdownNow();
                closed.countDown();
            }
        }
    }
}
