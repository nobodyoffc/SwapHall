package org.freecash.swaphall;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.freecash.swaphall.Model.*;
import static org.freecash.swaphall.MonitorSources.*;
import static org.freecash.swaphall.ProviderReport.*;

class ProviderReportTest {
    @TempDir Path dir;
    final long midnight=Instant.parse("2026-12-21T16:00:00Z").getEpochSecond();
    long now=midnight+3600;
    long index=0;
    Options options(String... flags) {
        List<String> a=new ArrayList<>(List.of("--data",dir.toString()));
        a.addAll(List.of(flags));
        return Options.parse(a.toArray(String[]::new));
    }
    Report report(String... args) throws SQLException {
        return read(options(args),Clock.fixed(Instant.ofEpochSecond(now),ZoneOffset.UTC));
    }
    MonitorStore store(String... args) throws SQLException {
        return new MonitorStore(options(args).path(),"binding-should-never-be-exported");
    }
    Head head(long height) { return new Head(height,digest("block"+height)); }
    Trace trace(List<String> network,int ms,int gap) {
        var t=new Trace();
        t.providers=network.subList(0,2);
        t.gap=(long)gap;
        boolean fch=network==FCH;
        for (int i=0;i<2;i++) {
            t.samples.add(new Sample(network.get(i),1,ms,fch?2L:null,fch?null:200,head(40+i*gap),0));
        }
        if (gap<=2) t.common=head(40);
        else t.issue="PROVIDER_LAG";
        return t;
    }
    void add(MonitorStore store,long at,String outcome,Trace fch,Trace bch) throws SQLException {
        boolean freeze="FROZEN".equals(outcome);
        long retry=freeze?0:at+60;
        store.save(new MonitorStore.Totals(++index,0,0,0,at,0,retry,freeze),
                new Monitor.Round(at-1,at,1000,outcome,fch,bch,null,retry,null));
    }
    void ok(MonitorStore store,long at,int ms) throws SQLException {
        add(store,at,"PROVIDERS_OK",trace(FCH,ms,0),trace(BCH,ms,0));
    }
    @Test void missingOrEmptyIsNeverReportedAsAvailable() throws Exception {
        assertThrows(Invalid.class,()->report());
        assertFalse(Files.exists(options().path()));
        try (var writer=store()) {
            var r=report();
            assertNull(r.successPct);
            assertNull(r.roundTime.p50Ms);
            assertNull(r.providers.get("ActorForth").availabilityPct);
            assertTrue(ReportView.text(r).contains("No recorded rounds"));
            assertFalse(ReportView.html(r).contains("NaN"));
        }
    }
    @Test void seesCommittedWalOnlyAndCannotWriteEvenWithQueryOnlyDisabled() throws Exception {
        Path db=options().path();
        try (var writer=store()) {
            ok(writer,now-180,123);
            try (var reader=open(db); var q=reader.createStatement()) {
                assertEquals(1,q.executeQuery("SELECT count(*) FROM samples").getInt(1));
                ok(writer,now-100,456);
                assertEquals(1,q.executeQuery("SELECT count(*) FROM samples").getInt(1));
                assertEquals(2,report().rounds);
                q.execute("PRAGMA query_only=OFF");
                assertThrows(SQLException.class,()->q.execute("DELETE FROM samples"));
            }
            try (var other=DriverManager.getConnection("jdbc:sqlite:"+db); var st=other.createStatement()) {
                other.setAutoCommit(false);
                st.execute("DELETE FROM samples");
                assertEquals(2,report().rounds);
                other.rollback();
            }
            assertEquals(2,writer.totals().rounds());
        }
        byte[] before=Files.readAllBytes(db);
        assertEquals(2,report().rounds);
        assertArrayEquals(before,Files.readAllBytes(db));
    }
    @Test void calendarDatesAndRollingWindowUseOnlyCompletedRounds() throws Exception {
        try (var writer=store()) {
            ok(writer,midnight-70,17);
            ok(writer,midnight,70);
            ok(writer,now,13);
            var today=report("--day","2026-12-22","--zone","Asia/Shanghai");
            assertEquals(2,today.rounds);
            assertEquals(8L,today.days.get("2026-12-22").reportedCharge);
            assertEquals(1,report("--day","2026-12-21","--zone","Asia/Shanghai").rounds);
            assertEquals(3,report("--day","2026-12-21").rounds);
            var hour=report("--hours","1");
            assertEquals(1,hour.rounds);
            assertEquals(13L,hour.providers.get("ActorForth").cleanRoundTime.p95Ms);
            assertEquals(1,hour.lateStarts);
            assertEquals(2,report("--zone","Asia/Shanghai").days.size());
        }
    }
    @Test void nearestRankAndPerDayCostsAreActualWindowCounts() throws Exception {
        try (var writer=store()) {
            for(int i=1;i<=100;i++) ok(writer,now-(100-i)*75,i);
            var r=report();
            Provider p=r.providers.get("fapi.cid.cash");
            assertEquals(100,p.queriedRounds);
            assertEquals(50L,p.cleanRoundTime.p50Ms);
            assertEquals(95L,p.cleanRoundTime.p95Ms);
            assertEquals(99L,p.cleanRoundTime.p99Ms);
            assertEquals(100L,p.cleanRoundTime.maxMs);
            assertEquals(100.0,p.availabilityPct);
            assertEquals(200L,p.reportedCharge);
            assertNull(r.providers.get("BCHBlockExplorer").reportedCharge);
            var day=r.days.values().iterator().next();
            assertEquals(400L,day.reportedCharge);
            assertEquals(200,day.bchRequests);
            assertEquals(200,day.fchQueries);
            assertEquals(100,day.providers.get("ActorForth").requests);
        }
    }
    @Test void aHealthyLaterRunCannotHideMissingCoverageAtTheEndOfAnOlderDay() throws Exception {
        try (var writer=store()) {
            ok(writer,midnight-1800,3);
            ok(writer,now,8);
            var r=report("--day","2026-12-21","--zone","Asia/Shanghai");
            assertEquals(1,r.successful);
            assertEquals(4L,r.days.get("2026-12-21").reportedCharge);
            assertTrue(ReportView.text(r).contains("window ended"));
        }
    }
    @Test void aRoundWhoseBchScanWasNotDueIsStillAccepted() throws Exception {
        try (var writer=store("--watch")) {
            var quiet=new Trace();
            quiet.providers=List.of();
            quiet.verification="NOT_DUE";
            add(writer,now,"CURRENT",trace(FCH,15,0),quiet);
            var r=report("--watch");
            assertEquals(1,r.successful);
        }
    }
    @Test void electrumAndActorForthRoundsAreReadAndNotCountedAsBackup() throws Exception {
        try (var writer=store()) {
            var b=trace(BCH,20,0);
            b.providers=List.of("Electrum","ActorForth");
            b.samples.set(0,new Sample("Electrum",1,20,null,200,head(40),0));
            add(writer,now,"PROVIDERS_OK",trace(FCH,15,0),b);
            var r=report();
            assertEquals(1,r.successful);
            assertEquals(0,r.bch.backupRounds);
            assertEquals(1,r.providers.get("Electrum").requests);
        }
    }
    @Test void backupSuccessDoesNotMaskTheOutageOrInflateLatency() throws Exception {
        try (var writer=store()) {
            ok(writer,now-75,10);
            var b=trace(BCH,20,0);
            b.providers=List.of("Blockchair","ActorForth");
            b.samples.set(0,new Sample("BCHBlockExplorer",1,15000,null,429,null,1));
            b.samples.add(new Sample("Blockchair",2,400,null,200,head(40),0));
            add(writer,now,"PROVIDERS_OK",trace(FCH,15,0),b);
            var r=report();
            var p=r.providers.get("BCHBlockExplorer");
            assertEquals(50.0,p.availabilityPct);
            assertEquals(10L,p.cleanRoundTime.p99Ms);
            assertEquals(1,p.lastHttpStatusCounts.get(429));
            assertEquals(1,r.bch.backupRounds);
            assertEquals(1,r.bch.acceptedWithBackup);
            assertEquals(6L,r.days.values().iterator().next().bchRequests);
            assertEquals(100.0,r.successPct);
            assertEquals(1,r.providers.get("Blockchair").queriedRounds);
        }
    }

    @Test void separatesLagConflictsAndNoQueryRounds() throws Exception {
        try (var writer=store()) {
            add(writer,now-180,"PROVIDERS_OK",trace(FCH,10,1),trace(BCH,12,2));
            Trace missing=new Trace();
            missing.issue="READ_FAILED_IOException";
            for(String name:FCH) missing.samples.add(new Sample(name,0,0,null,null,null,1));
            add(writer,now-90,"PAUSED",missing,trace(BCH,15,3));
            var fork=trace(BCH,20,0);
            fork.common=null;
            fork.issue="HASH_CONFLICT";
            fork.samples.set(1,new Sample("ActorForth",1,20,null,200,new Head(40,digest("fork")),0));
            add(writer,now,"FROZEN",trace(FCH,9,0),fork);
            var r=report();
            assertEquals(3,r.disagreements);
            assertEquals(1,r.fch.verifiedLag);
            assertEquals(1,r.bch.verifiedLag);
            assertEquals(1,r.bch.overTwo);
            assertEquals(1,r.bch.hashConflicts);
            assertEquals(1,r.paused);
            assertEquals(1,r.frozenRounds);
            assertTrue(r.frozen);
            assertEquals(1,r.providers.get(FCH.get(0)).noQueryRounds);
            assertEquals(2,r.providers.get(FCH.get(0)).queriedRounds);
            assertEquals(2,r.providers.get(BCH.get(0)).lowerTipRounds);
            assertEquals(33.33,r.successPct);
            String html=ReportView.html(r);
            assertTrue(html.contains("HASH_CONFLICT"));
            assertFalse(html.contains("<script"));
            assertFalse(ProviderReport.JSON.toJson(r).contains("binding-should-never-be-exported"));
        }
    }
    @Test void watchIsSeparateAndCatchingUpCountsAsASuccessfulRead() throws Exception {
        try (var writer=store("--watch")) {
            add(writer,now-30,"CATCHING_UP",trace(FCH,25,1),trace(BCH,8,0));
            assertThrows(Invalid.class,()->report());
            Report watch=report("--watch");
            assertEquals(1,watch.catchingUp);
            assertEquals(1,watch.successful);
            assertFalse(watch.tradingEnabled);
        }
    }
    @Test void retentionDoesNotConvertLifetimeTotalsIntoDailyUsage() throws Exception {
        // Recreate an already trimmed 2,048-row journal without thousands of disk syncs.
        try (var writer=store()) {
            ok(writer,now,12);
            try(var db=DriverManager.getConnection("jdbc:sqlite:"+options().path());var st=db.createStatement()) {
                st.execute("""
                        WITH RECURSIVE seq(n) AS (SELECT 2 UNION ALL SELECT n+1 FROM seq WHERE n<2049)
                        INSERT INTO samples SELECT seq.n,json_set(samples.body,
                        '$.startedAt',json_extract(body,'$.startedAt')-65*(2049-seq.n),
                        '$.finishedAt',json_extract(body,'$.finishedAt')-65*(2049-seq.n),
                        '$.retryAfter',json_extract(body,'$.retryAfter')-65*(2049-seq.n))
                        FROM samples,seq WHERE samples.n=1
                        """);
                st.execute("DELETE FROM samples WHERE n=1");
                st.execute("UPDATE stats SET body=json_set(body,'$.rounds',2049)");
                Report r=report("--hours","72");
                assertEquals(2048,r.rounds);
                assertEquals(2049,r.lifetimeRounds);
                assertTrue(ReportView.text(r).contains("pruned"));
                st.execute("DELETE FROM samples WHERE n=20");
                assertThrows(Invalid.class,()->report());
            }
        }
    }
    @Test void rejectsBadOptionsAndInvalidTime() throws Exception {
        assertThrows(IllegalArgumentException.class,()->options("--hours","0"));
        assertThrows(IllegalArgumentException.class,()->options("--day","2026-12-21","--hours","5"));
        assertThrows(IllegalArgumentException.class,()->options("--html","--json"));
        assertThrows(IllegalArgumentException.class,()->options("--broadcast"));
        try(var writer=store()) {
            ok(writer,now+40,3);
            assertThrows(Invalid.class,()->report());
        }
    }
}
