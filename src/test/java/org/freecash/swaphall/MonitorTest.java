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
        assertTrue(range(x,x,3,1,(f,h)->{ throw new AssertionError(); }).window().frames().isEmpty());
        assertThrows(Fork.class,()->range(x,new Head(41,digest("fork")),3,1,(f,h)->null));
        assertThrows(Behind.class,()->range(x,new Head(40,digest("old")),3,1,(f,h)->null));
    }

    private static Head chainAt(long h) { return new Head(h,digest("chain"+h)); }
    private static Window chainWindow(Head from,long end) {
        List<Frame> frames=new ArrayList<>();
        for (long h=from.height()+1;h<=end;h++) frames.add(new Frame(chainAt(h),chainAt(h-1).hash(),100+h,List.of()));
        return new Window(from,chainAt(end),frames);
    }

    @Test void catchingUpReadsConsecutiveWindowsInOneRound() throws Exception {
        Head after=chainAt(40);
        List<Long> starts=new ArrayList<>();
        MonitorSources.Reader reader=(from,end)->{ starts.add(from.height()); return chainWindow(from,end); };
        var two=range(after,chainAt(60),6,2,reader);
        assertEquals(List.of(40L,46L),starts);
        assertEquals(chainAt(52),two.window().tip());
        assertEquals(12,two.window().frames().size());
        starts.clear();
        var all=range(after,chainAt(60),6,10,reader);
        assertEquals(List.of(40L,46L,52L,58L),starts);
        assertEquals(chainAt(60),all.window().tip());
        all.window().verify(after);
        // The common tip must be the block actually reached.
        assertThrows(Conflict.class,()->range(after,new Head(60,digest("other")),6,10,reader));
        // Each window must start where the previous one ended.
        assertThrows(Fork.class,()->range(after,chainAt(60),6,10,(from,end)->chainWindow(chainAt(from.height()+1),end+1)));
        assertThrows(IllegalArgumentException.class,()->range(after,chainAt(60),6,0,reader));
        // A budget or outage after verified windows keeps them; a conflict never does.
        var partial=range(after,chainAt(60),6,10,(from,end)->{
            if (from.height()>=52) throw new IllegalStateException("Outside read-only budget");
            return chainWindow(from,end);
        });
        assertEquals(chainAt(52),partial.window().tip());
        assertThrows(IllegalStateException.class,()->range(after,chainAt(60),6,10,(from,end)->{
            throw new IllegalStateException("Outside read-only budget");
        }));
        assertThrows(BlockConflict.class,()->range(after,chainAt(60),6,10,(from,end)->{
            if (from.height()>=46) throw new BlockConflict();
            return chainWindow(from,end);
        }));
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
            // The hall's own node in the first slot: a full window with no Blockchair request.
            var fresh=new HistoryTest.BchReplies();
            var own=new Trace();
            var viaNode=MonitorSources.bch(pool,new Head(40,HistoryTest.anchor.hash()),Set.of(HistoryTest.bch),own,
                    BchCheck.NODE,fresh,fresh,url->{throw new AssertionError(url);});
            assertEquals(41,viaNode.window().tip().height());
            assertEquals(List.of("BCHN node","ActorForth"),own.providers);
            assertEquals("BCHN node",own.samples.get(0).name());
            assertEquals(0,fresh.backup);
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

    @Test void bchIsReadOnItsOwnIntervalWithoutProviderCallsInBetween() throws Exception {
        var paced=new Monitor.Settings(Monitor.Mode.WATCH,60,180,8787);
        List<Long> bchReads=new ArrayList<>();
        boolean[] failBch={false};
        Monitor.Fetch counting=(n,anchor,addresses,t)->{
            if (n==Network.BCH) {
                bchReads.add(time);
                if (failBch[0]) throw new java.io.IOException("down");
            }
            return capture(n,anchor,addresses,t);
        };
        try (var db=ledger();var s=store();var m=new Monitor(paced,s,db,clock)) {
            for (int round=0;round<4;round++) {
                var h=m.poll(counting);
                assertEquals("CURRENT",h.state());
                if (round==1) assertEquals("NOT_DUE",h.latest().getAsJsonObject("bch").get("verification").getAsString());
                time+=60;
            }
            // Read at 1000, quiet at 1060 and 1120, due again at 1180.
            assertEquals(List.of(1000L,1180L),bchReads);
            failBch[0]=true;
            time=1360;
            assertEquals("PAUSED",m.poll(counting).state());
            failBch[0]=false;
            // The retry comes 120 s later, before BCH is due again: a failed read is retried anyway.
            time=1480;
            assertEquals("CURRENT",m.poll(counting).state());
            time=1540;
            m.poll(counting);
            assertEquals(List.of(1000L,1180L,1360L,1480L),bchReads);
        }
        Files.writeString(dir.resolve("monitor.json"),
                "{\"mode\":\"WATCH\",\"intervalSeconds\":360,\"bchIntervalSeconds\":1200,\"port\":8787}");
        var read=Monitor.readSettings(dir);
        assertEquals(360,read.intervalSeconds());
        assertEquals(1200,read.bchIntervalSeconds());
        assertThrows(IllegalArgumentException.class,()->new Monitor.Settings(Monitor.Mode.WATCH,360,300,8787));
        assertThrows(IllegalArgumentException.class,()->new Monitor.Settings(Monitor.Mode.WATCH,360,3601,8787));
        Files.writeString(dir.resolve("monitor.json"),
                "{\"mode\":\"WATCH\",\"intervalSeconds\":360,\"bchInterval\":1200,\"port\":8787}");
        assertThrows(IllegalArgumentException.class,()->Monitor.readSettings(dir));
    }

    @Test void conflictPausesThenPersistsWithoutPolling() throws Exception {
        for (int round=1;round<=Monitor.CONFLICT_ROUNDS;round++) {
            // The count survives a restart, and an outage in between does not reset it.
            try (var db=ledger();var s=store();var m=new Monitor(watch,s,db,clock)) {
                if (round==3) {
                    assertEquals("PAUSED",m.poll((n,a,w,t)->{throw new java.io.IOException("down");}).state());
                    time+=1800;
                }
                var h=m.poll((n,a,w,t)->{throw new Conflict();});
                assertEquals(round<Monitor.CONFLICT_ROUNDS?"PAUSED":"FROZEN",h.state());
                assertFalse(h.serving());
                assertEquals(round,h.totals().conflictRounds());
                assertEquals(round<Monitor.CONFLICT_ROUNDS?Coverage.INCOMPLETE:Coverage.FORK,db.status().coverage());
            }
            time+=1800;
        }
        time+=9000;
        try (var db=ledger();var s=store();var m=new Monitor(watch,s,db,clock)) {
            assertEquals("FROZEN",m.poll((n,a,w,t)->{throw new AssertionError();}).state());
            assertEquals(Monitor.CONFLICT_ROUNDS,s.totals().conflicts());
        }
        assertThrows(IllegalArgumentException.class,()->new MonitorStore(dir.resolve("stats.db"),"changed"));
    }

    /** Two providers' chains above the fixture's cutoffs, read as the live monitor reads them. */
    private final class Chains implements Monitor.Fetch {
        final Map<Network,Window> tail=new EnumMap<>(Network.class);
        List<Head> other;
        int lookups;
        @Override public Chain read(Network n,Head after,Set<String> w,Trace t) throws Exception {
            var c=LedgerTest.config();
            Window first=capture(n,c.start().get(n),w,t).window();
            List<Frame> all=new ArrayList<>(first.frames());
            if (tail.containsKey(n)) all.addAll(tail.get(n).frames());
            Head common=all.get(all.size()-1).block();
            t.common=common;
            t.gap=0L;
            return range(after,common,50,1,(from,end)->new Window(from,common,
                    all.stream().filter(f->f.block().height()>from.height()).toList()));
        }
        @Override public List<Head> heads(Network n,long from,long to) throws Exception {
            lookups++;
            var c=LedgerTest.config();
            List<Head> all=new ArrayList<>(List.of(c.start().get(n)));
            (n==Network.FCH?LedgerTest.fch(c):LedgerTest.bch(c)).read(c.start().get(n),c.watches(n).keySet())
                    .frames().forEach(f->all.add(f.block()));
            if (tail.containsKey(n)) tail.get(n).frames().forEach(f->all.add(f.block()));
            var mine=all.stream().filter(h->h.height()>=from && h.height()<=to).toList();
            return other==null?mine:agreed(mine,other);
        }
    }

    private static Window joined(Window a,Window b) {
        List<Frame> frames=new ArrayList<>(a.frames());
        frames.addAll(b.frames());
        return new Window(a.anchor(),b.tip(),frames);
    }

    // 2026-12-28: both FAPI servers replaced FCH block 3,586,681, first reporting one block less.
    @Test void aReplacedTipIsFollowedWithoutTheOperator() throws Exception {
        for (Network n:List.of(Network.FCH,Network.BCH)) {
            var chains=new Chains();
            Path at=Files.createDirectories(dir.resolve(n.name()));
            try (var db=new Ledger(at.resolve("l.db"),LedgerTest.config(),true);
                 var s=new MonitorStore(at.resolve("s.db"),"t");var m=new Monitor(watch,s,db,clock)) {
                assertEquals("CURRENT",m.poll(chains).state());
                var settled=LedgerTest.branch(db.status().tips().get(n),5,"shared");
                chains.tail.put(n,settled);
                time+=60;
                assertEquals("CURRENT",m.poll(chains).state());
                Head shared=settled.tip();
                String sid=db.config().dealers().get(0).sid();
                var entries=db.page(sid,0,100,false).entries();
                chains.tail.put(n,joined(settled,LedgerTest.branch(shared,1,"lost")));
                time+=60;
                assertEquals("CURRENT",m.poll(chains).state());

                chains.tail.put(n,settled);
                time+=60;
                var h=m.poll(chains);
                assertEquals("PAUSED",h.state());
                assertEquals("BEHIND_CHECKPOINT",h.latest().getAsJsonObject(n.name().toLowerCase()).get("issue").getAsString());
                assertEquals(0,chains.lookups);

                var won=LedgerTest.branch(shared,3,"won");
                chains.tail.put(n,joined(settled,won));
                time=h.totals().retryAfter();
                h=m.poll(chains);
                assertEquals("PAUSED",h.state());
                assertFalse(h.serving());
                var trace=h.latest().getAsJsonObject(n.name().toLowerCase());
                assertEquals("REORGANIZED",trace.get("issue").getAsString());
                assertEquals(1,trace.getAsJsonObject("rolledBack").getAsJsonArray("removed").size());
                assertEquals(shared,db.status().tips().get(n));

                time=h.totals().retryAfter();
                h=m.poll(chains);
                assertEquals("CURRENT",h.state());
                assertTrue(h.serving());
                assertEquals(won.tip(),db.status().tips().get(n));
                assertEquals(entries,db.page(sid,0,100,false).entries());
                assertEquals(0,h.totals().conflicts());
                assertEquals(1,chains.lookups);
            }
        }
    }

    @Test void onlyAnAgreedShortReplacementIsFollowed() throws Exception {
        var chains=new Chains();
        try (var db=ledger();var s=store();var m=new Monitor(watch,s,db,clock)) {
            m.poll(chains);
            Head shared=db.status().tips().fch();
            chains.tail.put(Network.FCH,LedgerTest.branch(shared,Monitor.maxRollback(Network.FCH)+1,"lost"));
            time+=60;
            assertEquals("CURRENT",m.poll(chains).state());
            Head checkpoint=db.status().tips().fch();
            // The other provider still has the old blocks: wait, and keep the ledger as it is.
            chains.other=List.of(checkpoint);
            chains.tail.put(Network.FCH,LedgerTest.branch(shared,Monitor.maxRollback(Network.FCH)+5,"won"));
            time+=60;
            var h=m.poll(chains);
            assertEquals("PAUSED",h.state());
            assertEquals("HASH_CONFLICT",h.latest().getAsJsonObject("fch").get("issue").getAsString());
            assertEquals(checkpoint,db.status().tips().fch());
            // Both agree, but the shared block is deeper than the limit.
            chains.other=null;
            time=h.totals().retryAfter();
            assertEquals("FROZEN",m.poll(chains).state());
            assertEquals(checkpoint,db.status().tips().fch());
            assertEquals(Coverage.FORK,db.status().coverage());
        }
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
