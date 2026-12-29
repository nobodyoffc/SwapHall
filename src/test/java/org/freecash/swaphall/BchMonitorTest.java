package org.freecash.swaphall;

import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.freecash.swaphall.BchCheck.*;
import static org.freecash.swaphall.Model.*;
import static org.freecash.swaphall.MonitorSources.*;

class BchMonitorTest {
    private final ExecutorService pool=Executors.newFixedThreadPool(2);
    private final HistoryTest.BchReplies replies=new HistoryTest.BchReplies();
    private final Trace trace=new Trace();
    private final List<String> urls=Collections.synchronizedList(new ArrayList<>());
    @TempDir Path temp;
    @AfterEach void close() { pool.shutdownNow(); }

    private synchronized JsonObject reply(String url) throws Exception {
        urls.add(url);
        return replies.read(url);
    }
    private Chain poll(Get request) throws Exception {
        return bch(pool,null,Set.of(),trace,request,request,request);
    }
    private Get change(String field,Object value) {
        return url->{
            var row=reply(url);
            if (url.equals(BOOK)) {
                var index=row.getAsJsonObject("blockbook");
                if (field.equals("inSync")) index.addProperty(field,(boolean)value);
                if (field.equals("bestHeight")) index.addProperty(field,(int)value);
            } else if (url.startsWith(ACTOR) && field.equals("initialblockdownload"))
                row.addProperty(field,(boolean)value);
            return row;
        };
    }
    @Test void replaceOnlyOneExplicitlySyncingProviderAndKeepReason() throws Exception {
        for (String field:List.of("inSync","bestHeight","initialblockdownload")) {
            Trace t=new Trace();
            Get input=change(field,switch(field) {
                case "bestHeight" -> 40;
                case "inSync" -> false;
                default -> true;
            });
            var result=bch(pool,null,Set.of(),t,input,input,input);
            assertEquals(41,result.common().height());
            assertEquals(3,t.operations.size());
            assertEquals(1,t.samples.stream().filter(s->s.failures()==1).count());
            assertTrue(t.providers.contains("Blockchair"));
            assertFalse(t.providers.contains(t.replaced));
            var operation=t.operations.stream().filter(op->op.provider().equals(t.replaced)).findFirst().orElseThrow();
            assertEquals("TIP",operation.kind());
            assertEquals(switch(field) {
                case "bestHeight" -> "INDEX_BEHIND_NODE";
                case "inSync" -> "INDEX_SYNCING";
                default -> "INITIAL_BLOCK_DOWNLOAD";
            },operation.result());
        }
    }
    @Test void bothPrimariesUnavailableNeverAcceptOneReply() {
        assertThrows(IllegalArgumentException.class,()->poll(url->{
            var row=change("inSync",false).read(url);
            if (url.startsWith(ACTOR)) row.addProperty("initialblockdownload",true);
            return row;
        }));
        assertEquals("BOTH_PRIMARIES_UNAVAILABLE",trace.failureCode);
        assertEquals(0,replies.backup);
    }
    @Test void malformedOrWrongNetworkIsNeverAnOutage() {
        for (String scenario:List.of("network","flag","tip","ahead","error","http")) {
            Trace t=new Trace();
            Get input=url->{
                var row=reply(url);
                if (!url.equals(BOOK)) return row;
                var index=row.getAsJsonObject("blockbook");
                index.addProperty("inSync",false);
                switch(scenario) {
                    case "network" -> row.getAsJsonObject("backend").addProperty("chain","test");
                    case "flag" -> index.addProperty("inSync","false");
                    case "tip" -> row.getAsJsonObject("backend").remove("bestBlockHash");
                    case "ahead" -> index.addProperty("bestHeight",42);
                    case "error" -> row.addProperty("error","redacted-body");
                    case "http" -> throw new java.io.IOException("redacted-body");
                }
                return row;
            };
            assertThrows(Exception.class,()->bch(pool,null,Set.of(),t,input,input,input));
            assertNotNull(t.failureCode);
            assertFalse(JSON.toJson(t).contains("redacted-body"));
            assertNull(t.replaced);
            assertEquals(0,replies.backup);
        }
    }
    @Test void sameHeightConflictOutranksSyncingSignal() {
        assertThrows(Conflict.class,()->poll(url->{
            var row=change("inSync",false).read(url);
            if (url.startsWith(ACTOR)) row.addProperty("bestblockhash",digest("other"));
            return row;
        }));
        assertEquals("HASH_CONFLICT",trace.failureCode);
        assertEquals(0,replies.backup);
    }
    @Test void backupCannotContradictTheRejectedOrRemainingTip() {
        assertThrows(Conflict.class,()->poll(url->{
            var row=change("inSync",false).read(url);
            if (url.startsWith(CHAIR)) row.getAsJsonObject("data").addProperty("best_block_hash",digest("other"));
            return row;
        }));
        assertEquals(1,replies.backup);
        assertEquals("HASH_CONFLICT",trace.failureCode);
    }
    @Test void syncingPeerCannotHideAConflictWithTheSavedCheckpoint() {
        Get request=url->{
            var row=change("inSync",false).read(url);
            if (url.startsWith(ACTOR)) {
                row.addProperty("blocks",42);
                row.addProperty("bestblockhash",digest("later"));
            }
            return row;
        };
        var saved=new Head(41,digest("different checkpoint"));
        assertThrows(Conflict.class,()->bch(pool,saved,Set.of(HistoryTest.bch),trace,request,request,request));
        assertEquals("HASH_CONFLICT",trace.failureCode);
        assertEquals(0,replies.backup);
    }
    @Test void incompleteCompactEvidencePausesWithoutReplacingAnAvailablePeer() {
        Get input=bookHigher(1,"invalid");
        assertThrows(IllegalArgumentException.class,()->poll(input));
        assertEquals("INVALID_HASH",trace.failureCode);
        assertEquals("HEADER",trace.failedOperation);
        assertNull(trace.common);
        assertEquals(0,replies.backup);
    }
    @Test void backupLaggingBehindActorStillChecksItsOwnIndexState() {
        Get request=url->{
            var row=change("inSync",false).read(url);
            if (url.equals(CHAIR+"stats")) row.getAsJsonObject("context").addProperty("state",40);
            return row;
        };
        assertThrows(IllegalArgumentException.class,()->poll(request));
        assertEquals("BACKUP_INDEX_BEHIND",trace.failureCode);
        assertNull(trace.common);
        assertEquals(1,replies.backup);
    }
    @Test void backupFailurePausesAndDoesNotTryAnotherPair() {
        assertThrows(java.io.IOException.class,()->poll(url->{
            if (url.startsWith(CHAIR)) throw new BchProviders.Unavailable("never log this");
            return change("inSync",false).read(url);
        }));
        assertEquals("UNAVAILABLE",trace.failureCode);
        assertEquals(3,trace.operations.size());
        assertFalse(JSON.toJson(trace).contains("never log this"));
    }

    private Get bookHigher(int gap,String hash) {
        return url->{
            if (url.equals(BOOK+"block-index/41")) {
                urls.add(url);
                var result=new JsonObject();
                result.addProperty("blockHash",hash);
                return result;
            }
            var row=reply(url);
            if (url.equals(BOOK)) {
                row.getAsJsonObject("blockbook").addProperty("bestHeight",41+gap);
                row.getAsJsonObject("backend").addProperty("blocks",41+gap);
                row.getAsJsonObject("backend").addProperty("bestBlockHash",digest("higher"));
            }
            return row;
        };
    }
    @Test void higherBlockbookNeedsOneHashLookupAndNoTransactions() throws Exception {
        var result=poll(bookHigher(2,HistoryTest.hash));
        assertEquals(41,result.common().height());
        assertEquals("BLOCKBOOK_HEIGHT_HASH",trace.verification);
        assertEquals(3,urls.size());
        assertTrue(urls.contains(BOOK+"block-index/41"));
        assertEquals(1,trace.operations.stream().filter(o->o.kind().equals("HEADER")).count());
        assertNull(result.window());
    }
    @Test void wrongHeightHashFreezesAndOversizedGapPauses() {
        assertThrows(Conflict.class,()->poll(bookHigher(1,digest("fork"))));
        assertEquals("HASH_CONFLICT",trace.failureCode);
        var next=new Trace();
        var input=bookHigher(3,HistoryTest.hash);
        assertThrows(Lag.class,()->bch(pool,null,Set.of(),next,input,input,input));
        assertEquals("PROVIDER_LAG",next.failureCode);
        assertEquals(2,next.operations.size());
        assertEquals(0,replies.backup);
    }

    private Get actorHigher(int gap,boolean corrupt) {
        Map<String,String> headers=new HashMap<>();
        String prev=HistoryTest.hash;
        for(int j=0;j<gap;j++) {
            var bytes=new byte[80];
            var hash=HexFormat.of().parseHex(prev);
            for(int i=0;i<32;i++) bytes[35-i]=hash[i];
            bytes[0]=1;
            prev=BlockProof.hash(bytes);
            if(corrupt && j==0) bytes[0]=2;
            headers.put(prev,HexFormat.of().formatHex(bytes));
        }
        String top=prev;
        return url->{
            if (url.startsWith(ACTOR+"blockchain/getBlockHeader/")) {
                urls.add(url);
                var result=new JsonObject();
                result.addProperty("rawHeader",headers.get(url.substring(url.lastIndexOf('/')+1)));
                return result;
            }
            var row=reply(url);
            if (url.startsWith(ACTOR)) {
                row.addProperty("bestblockhash",top);
                row.addProperty("blocks",41+gap);
            }
            return row;
        };
    }
    @Test void rawHeaderWalkMustLinkToBothTipsAndHashEveryHeader() throws Exception {
        assertEquals(HistoryTest.hash,poll(actorHigher(2,false)).common().hash());
        assertEquals(4,urls.size());
        assertEquals("ACTOR_HEADER_CHAIN",trace.verification);
        var t=new Trace();
        var corrupt=actorHigher(2,true);
        assertThrows(Conflict.class,()->bch(pool,null,Set.of(),t,corrupt,corrupt,corrupt));
        assertEquals("HASH_CONFLICT",t.failureCode);
        assertEquals(0,replies.backup);
    }
    @Test void backupAheadUsesBoundedHeightLookup() throws Exception {
        var result=poll(url->{
            if (url.equals(CHAIR+"dashboards/block/41?limit=0")) return reply(CHAIR+"dashboards/block/41");
            var row=change("bestHeight",40).read(url);
            if (url.equals(CHAIR+"stats")) {
                row.getAsJsonObject("data").addProperty("best_block_height",42);
                row.getAsJsonObject("data").addProperty("best_block_hash",digest("new block"));
            }
            return row;
        });
        assertEquals(41,result.common().height());
        assertEquals("BLOCKCHAIR_HEIGHT_HASH",trace.verification);
        assertEquals(4,trace.operations.size());
    }

    @Test void actorAheadAfterBlockchairReplacesBookUsesActorHeader() throws Exception {
        var headers=actorHigher(1,false);
        var result=poll(url->url.equals(BOOK)?change("inSync",false).read(url):headers.read(url));
        assertEquals(41,result.common().height());
        assertEquals("ACTOR_HEADER_CHAIN",trace.verification);
        assertEquals(4,trace.operations.size());
    }
    @Test void watchRetainsFullHistoryChecksAndStopsOnTransactionDisagreement() throws Exception {
        Get watch=url->{
            var row=actorHigher(1,false).read(url);
            if (url.startsWith(ACTOR+"address/")) row.getAsJsonArray("txs").remove(0);
            return row;
        };
        assertThrows(IllegalArgumentException.class,()->bch(pool,HistoryTest.anchor,Set.of(HistoryTest.bch),trace,watch,watch,watch));
        assertEquals("FULL_BLOCK",trace.verification);
        assertEquals("HISTORY_DISAGREEMENT",trace.failureCode);
        assertEquals(0,replies.backup);
        assertTrue(trace.operations.stream().anyMatch(c->c.kind().equals("BLOCK")));
        assertTrue(trace.operations.stream().anyMatch(c->c.kind().equals("ADDRESS")));
    }
    @Test void olderRoundsKeepTheirCauseAndNewOnesCarryTimedOperations() throws Exception {
        long now=1_800_000_000L;
        var options=ProviderReport.Options.parse("--data",temp.toString());
        var clock=Clock.fixed(Instant.ofEpochSecond(now),ZoneOffset.UTC);
        try(var db=new MonitorStore(options.path(),"demo")) {
            var legacy=new Trace();
            legacy.issue="READ_FAILED_IllegalArgumentException";
            db.save(new MonitorStore.Totals(1,1,0,0,0,1,now, false),
                    new Monitor.Round(now-361,now-360,1000,"PAUSED",new Trace(),legacy,null,now,null));
            // Use the original journal shape, with no operations key.
            try(var old=java.sql.DriverManager.getConnection("jdbc:sqlite:"+options.path());var sql=old.createStatement()) {
                sql.execute("UPDATE samples SET body=json_remove(body,'$.fch.operations','$.bch.operations')");
            }
            try (var monitor=new Monitor(new Monitor.Settings(Monitor.Mode.PROVIDERS,180,8787),db,null,clock)) {
                Get input=change("bestHeight",40);
                var health=monitor.poll((n,a,w,t)->{
                    if (n==Network.BCH) return bch(pool,a,w,t,input,input,input);
                    t.common=head(10);
                    t.gap=0L;
                    t.providers=ProviderReport.FCH;
                    for(String host:t.providers) {
                        t.samples.add(new Sample(host,1,4,2L,null,t.common,0));
                        t.operations.add(new Operation(host,"TIP",4,null,"OK"));
                    }
                    return new Chain(t.common,null);
                });
                assertEquals("PROVIDERS_OK",health.state());
                assertFalse(health.tradingEnabled());
            }
            var r=ProviderReport.read(options,clock);
            assertEquals(2,r.rounds);
            assertEquals(1,r.legacyRounds);
            assertEquals(2,r.events.size());
            assertEquals(1,r.events.get(0).round());
            assertEquals(1,r.operations.get("BCHBlockExplorer").get("TIP").failures);
            assertEquals(1,r.operations.get("ActorForth").get("TIP").time.count);
            assertEquals(1,r.bch.acceptedWithBackup);
            assertEquals(1,r.bch.issues.get("READ_FAILED_IllegalArgumentException"));
            assertTrue(ReportView.text(r).contains("INDEX_BEHIND_NODE"));
            assertTrue(ReportView.html(r).contains("Blockchair accepted"));
            assertTrue(ProviderReport.JSON.toJson(r).contains("legacyRounds"));
        }
    }
    private Head head(long height) { return new Head(height,digest("height"+height)); }
}
