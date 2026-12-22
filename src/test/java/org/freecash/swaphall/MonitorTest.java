package org.freecash.swaphall;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.freecash.swaphall.Model.*;
import static org.freecash.swaphall.MonitorSources.*;
import static org.junit.jupiter.api.Assertions.*;

class MonitorTest {
    @TempDir Path dir;
    private final Monitor.Settings watch=new Monitor.Settings(Monitor.Mode.WATCH,60,8787);
    long time=1000;
    private final Clock clock=new Clock() {
        public Instant instant() { return Instant.ofEpochSecond(time); }
        public ZoneId getZone(){ return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone){ return this; }
    };
    MonitorStore store() throws Exception { return new MonitorStore(dir.resolve("stats.db"),"tests"); }
    Ledger ledger() throws Exception { return new Ledger(dir.resolve("ledger.db"),LedgerTest.config(),true); }

    Chain capture(Network n,Head anchor,Set<String> addresses,Trace trace) throws Exception {
        var c=LedgerTest.config();
        var w=(n==Network.FCH?LedgerTest.fch(c):LedgerTest.bch(c)).read(anchor,addresses);
        trace.samples.add(new Sample(n.name(),2,5,3L,null,w.tip(),0));
        trace.common=w.tip();
        return new Chain(w.tip(),w);
    }

    @Test void commonBlocksHaveToMatchAndQuietWindowsCostNoHistory() throws Exception {
        Head x=new Head(41,digest("x"));
        var t=new Trace();
        assertEquals(x,common(x,x,t,h->{ throw new AssertionError(); }));
        assertThrows(Conflict.class,()->common(x,new Head(41,digest("fork")),t,h->x));
        assertThrows(Lag.class,()->common(new Head(44,digest("far")),x,t,h->{ throw new AssertionError(); }));
        for (int d:List.of(1,2)) {
            Head high=new Head(41+d,digest("newer"));
            assertEquals(x,common(x,high,t,h->{ assertEquals(41,h); return x; }));
            assertThrows(Conflict.class,()->common(high,x,t,h->new Head(41,digest("other"))));
        }
        assertTrue(range(x,x,3,h->{ throw new AssertionError(); }).window().frames().isEmpty());
        assertThrows(Fork.class,()->range(x,new Head(41,digest("fork")),3,h->null));
        assertThrows(Behind.class,()->range(x,new Head(40,digest("old")),3,h->null));
    }

    @Test void bchParallelPrefetchReusesHistoryAndChecksTheLowerBlock() throws Exception {
        var pool=Executors.newFixedThreadPool(2);
        try {
            var replies=new HistoryTest.BchReplies();
            var trace=new Trace();
            var barrier=new CyclicBarrier(2);
            BchCheck.Get concurrent=url->{
                if (url.equals(BchCheck.BOOK) || url.endsWith("getBlockchainInfo"))
                    barrier.await(3,TimeUnit.SECONDS);
                synchronized(replies) {
                    var reply=replies.read(url);
                    if (url.endsWith("getBlockchainInfo")) {
                        reply.addProperty("blocks",42);
                        reply.addProperty("bestblockhash",digest("new"));
                    }
                    return reply;
                }
            };
            var checked=MonitorSources.bch(pool,HistoryTest.anchor,Set.of(HistoryTest.bch),trace,
                    concurrent,concurrent,url->{throw new AssertionError();});
            assertEquals(1,trace.gap);
            assertEquals(41,checked.window().tip().height());
            assertEquals(1,checked.window().frames().size());
            assertEquals(8,replies.requests);
            assertEquals(0,replies.backup);
            assertThrows(Conflict.class,()->MonitorSources.bch(pool,null,Set.of(),new Trace(),
                    replies,url->{var obj=replies.read(url); obj.addProperty("bestblockhash",digest("fork"));return obj;},
                    url->{throw new AssertionError();}));
            replies.offline=BchCheck.BOOK;
            var failover=new Trace();
            var healthy=MonitorSources.bch(pool,null,Set.of(),failover,replies,replies,replies);
            assertEquals(41,healthy.common().height());
            assertEquals(List.of("Blockchair","ActorForth"),failover.providers);
        } finally { pool.shutdownNow(); }
    }

    @Test void outageDoesNotCommitHalfRoundAndCooldownSurvivesRestart() throws Exception {
        try (var db=ledger();var s=store();var m=new Monitor(watch,s,db,clock)) {
            var state=m.poll((n,anchor,addresses,t)->{
                if (n==Network.BCH) throw new java.io.IOException("secret-must-not-leak");
                return capture(n,anchor,addresses,t);
            });
            assertEquals("PAUSED",state.state());
            assertFalse(JSON.toJson(state).contains("secret-must-not-leak"));
            assertEquals(1120,state.totals().retryAfter());
            assertEquals(db.config().start(),db.status().tips());
            assertFalse(state.serving());
        }
        try (var db=ledger();var s=store();var m=new Monitor(watch,s,db,clock)) {
            assertEquals(1,m.poll((n,a,w,t)->{throw new AssertionError();}).totals().rounds());
            time=1120;
            var x=m.poll(this::capture);
            assertEquals("CURRENT",x.state());
            assertTrue(x.serving());
            assertEquals(1,x.totals().failures());
            assertEquals(6,x.providers().get("FCH").reportedCharge());
            assertEquals(3,db.page(db.config().dealers().get(0).sid(),0,100,false).entries().size());
            time+=151;
            assertEquals("STALE",m.health().state());
            assertFalse(m.health().serving());
        }
        try (var db=ledger();var s=store();var m=new Monitor(watch,s,db,clock)) {
            assertEquals(102,db.status().tips().fch().height());
            var h=m.poll(this::capture);
            assertTrue(h.serving());
            assertEquals(3,db.page(db.config().dealers().get(0).sid(),0,100,false).entries().size());
            assertEquals(3,h.totals().rounds());
        }
        assertEquals(1800,Monitor.delay(60,15));
    }

    @Test void conflictPersistsWithoutPolling() throws Exception {
        try (var db=ledger();var s=store();var m=new Monitor(watch,s,db,clock)) {
            assertEquals("FROZEN",m.poll((n,a,w,t)->{throw new Conflict();}).state());
            assertEquals(Coverage.FORK,db.status().coverage());
        }
        time+=9000;
        try (var db=ledger();var s=store();var m=new Monitor(watch,s,db,clock)) {
            assertEquals("FROZEN",m.poll((n,a,w,t)->{throw new AssertionError();}).state());
            assertEquals(1,s.totals().conflicts());
        }
        assertThrows(IllegalArgumentException.class,()->new MonitorStore(dir.resolve("stats.db"),"changed"));
    }

    @Test void incompleteBackfillIsNeverOfferedAsCurrent() throws Exception {
        try (var db=ledger();var s=store();var m=new Monitor(watch,s,db,clock)) {
            var state=m.poll((n,a,w,t)->{
                Chain c=capture(n,a,w,t);
                return new Chain(new Head(c.common().height()+1,digest("later")),c.window());
            });
            assertEquals("CATCHING_UP",state.state());
            assertFalse(state.serving());
        }
    }

    @Test void sampleModeCannotProduceDealerFeedOrCursors() throws Exception {
        var settings=new Monitor.Settings(Monitor.Mode.PROVIDERS,180,8787);
        var calls=new AtomicInteger();
        try (var s=store(); var m=new Monitor(settings,s,null,clock)) {
            var h=m.poll((n,a,w,t)->{
                calls.incrementAndGet();
                assertNull(a);
                assertTrue(w.isEmpty());
                return new Chain(new Head(12,digest(n.name())),null);
            });
            assertEquals("PROVIDERS_OK",h.state());
            assertFalse(h.serving() || h.tradingEnabled());
            assertEquals(2,calls.get());
            assertFalse(h.latest().has("checkpoint"));
            time+=391;
            assertEquals("STALE",m.health().state());
            assertFalse(m.health().serving());
        }
    }

    @Test void wrongSettingsAndDemoWatchAreRejected() throws Exception {
        Files.writeString(dir.resolve("monitor.json"),"{\"mode\":\"PROVIDERS\",\"intervalSeconds\":60,\"port\":8787}");
        assertEquals(Monitor.Mode.PROVIDERS,Monitor.readSettings(dir).mode());
        assertThrows(IllegalArgumentException.class,()->new Monitor.Settings(Monitor.Mode.WATCH,1,8787));
        assertThrows(RuntimeException.class,()->Monitor.readWatch(Path.of("examples")));
        Files.writeString(dir.resolve("monitor.json"),"{\"mode\":\"WATCH\",\"mode\":\"PROVIDERS\"}");
        assertThrows(RuntimeException.class,()->Monitor.readSettings(dir));
    }

    private HttpResponse<String> get(int port,String path,boolean post) throws Exception {
        var r=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(3));
        if (post) r.POST(HttpRequest.BodyPublishers.noBody());
        return HttpClient.newHttpClient().send(r.build(),HttpResponse.BodyHandlers.ofString());
    }
    @Test void httpIsLoopbackReadOnlyAndSuppressesStaleHistory() throws Exception {
        try (var db=ledger();var s=store();var m=new Monitor(watch,s,db,clock);
             var http=new HallHttp(db,0,Map.of(),clock,m::health)) {
            http.start();
            int port=http.port();
            assertEquals(503,get(port,"/dealers",false).statusCode());
            assertEquals(405,get(port,"/payments/notify",true).statusCode());
            assertEquals(405,get(port,"/dealer/deliveries",true).statusCode());
            m.poll(this::capture);
            var reply=get(port,"/health",false);
            assertEquals(200,reply.statusCode());
            assertTrue(reply.body().contains("\"mode\":\"HISTORICAL\""));
            assertTrue(reply.body().contains("\"continuous\":true"));
            assertEquals(401,get(port,"/dealer/orders",false).statusCode());
            time+=200;
            assertEquals(503,get(port,"/health",false).statusCode());
            assertEquals(503,get(port,"/dealers",false).statusCode());
            assertTrue(get(port,"/monitor",false).body().contains("STALE"));
            assertTrue(get(port,"/monitor",false).body().contains("\"diagnosticsVersion\":2"));
        }
    }
}
