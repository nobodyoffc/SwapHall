package org.freecash.swaphall;

import com.google.gson.*;
import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;

/** Offline reporting for existing monitor journals. Never construct a monitor, ledger, or writable store. */
public final class ProviderReport {
    private static final String HELP = """
            Usage: java -jar swaphall-report.jar [--data DIR] [--watch] [--hours N | --day YYYY-MM-DD]
                                                 [--zone ZONE] [--json | --html]
            Default: data/providers-metrics.db, most recent 24 hours, UTC, text on stdout.
            --watch selects data/watch-metrics.db. --zone sets the calendar day boundaries.
            Example: java -jar swaphall-report.jar --day 2026-12-22 --zone Asia/Shanghai
            """;
    static final Gson JSON = new GsonBuilder().serializeNulls().setPrettyPrinting().create();
    static final List<String> FCH = List.of("fapi.freecash.org","fapi.cid.cash");
    // Electrum: the primary BCH source since 2026-12-23; Blockchair stays the backup.
    static final List<String> BCH = List.of("BCHBlockExplorer","ActorForth","Blockchair","Electrum");
    private static final Set<String> RESULTS = Set.of("PROVIDERS_OK","CURRENT","CATCHING_UP","PAUSED","FROZEN");
    private static final int RETAINED = 2048;

    record Options(Path data, boolean watch, ZoneId zone, LocalDate day, int hours, String format) {
        static Options parse(String... args) {
            Path data=Path.of("data");
            boolean watch=false;
            ZoneId zone=ZoneId.of("UTC");
            LocalDate day=null;
            int hours=24;
            String format="text";
            Set<String> used=new HashSet<>();
            for (int i=0; i<args.length; i++) {
                String flag=args[i];
                if (!used.add(flag)) throw new IllegalArgumentException();
                switch(flag) {
                    case "--data" -> data=Path.of(args[++i]);
                    case "--zone" -> zone=ZoneId.of(args[++i]);
                    case "--hours" -> hours=Integer.parseInt(args[++i]);
                    case "--day" -> day=LocalDate.parse(args[++i]);
                    case "--watch" -> watch=true;
                    case "--json","--html" -> {
                        if (!format.equals("text")) throw new IllegalArgumentException();
                        format=flag.substring(2);
                    }
                    default -> throw new IllegalArgumentException();
                }
            }
            if (hours<1 || hours>8760 || day!=null && used.contains("--hours")) throw new IllegalArgumentException();
            return new Options(data,watch,zone,day,hours,format);
        }
        Path path() { return data.resolve(watch?"watch-metrics.db":"providers-metrics.db"); }
    }

    public static void main(String[] args) {
        if (Arrays.equals(args,new String[]{"--help"})) { System.out.print(HELP); return; }
        System.setProperty("logback.configurationFile","swaphall-logback.xml");
        Options o;
        try { o=Options.parse(args); }
        catch (RuntimeException e) { System.err.print(HELP); System.exit(2); return; }
        try {
            var report=read(o,Clock.systemUTC());
            String output=switch(o.format) {
                case "json" -> JSON.toJson(report)+"\n";
                case "html" -> ReportView.html(report);
                default -> ReportView.text(report);
            };
            System.out.writeBytes(output.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            System.out.flush();
        } catch (Exception e) {
            String problem=e instanceof Invalid ? e.getMessage() :
                    "Cannot read the monitor journal. Check its schema, permissions and SQLite side files.";
            System.err.println("Report unavailable. "+problem);
            System.exit(1);
        }
    }

    static final class Invalid extends IllegalArgumentException {
        Invalid(String message) { super(message); }
    }
    private static void check(boolean ok) {
        if (!ok) throw new Invalid("Invalid or incomplete monitor history.");
    }
    private static long number(JsonObject obj,String key) {
        JsonPrimitive v=obj.getAsJsonPrimitive(key);
        check(v!=null && v.isNumber());
        long value=v.getAsBigDecimal().longValueExact();
        check(value>=0);
        return value;
    }

    /** Pin one snapshot, including any already committed WAL pages. No migration or checkpoint. */
    static Connection open(Path file) throws SQLException {
        if (!Files.isRegularFile(file)) throw new Invalid("Missing "+file.getFileName()+". Check the data directory and mode.");
        var db=DriverManager.getConnection("jdbc:sqlite:"+file.toAbsolutePath().toUri().toASCIIString()+"?mode=ro");
        try (var st=db.createStatement()) {
            st.execute("PRAGMA query_only=ON");
            st.execute("PRAGMA trusted_schema=OFF");
            db.setAutoCommit(false);
            return db;
        } catch (SQLException e) { db.close(); throw e; }
    }

    static Report read(Options options,Clock clock) throws SQLException {
        try (var db=open(options.path()); var st=db.createStatement()) {
            JsonObject stats;
            try (var rows=st.executeQuery("SELECT body FROM stats WHERE id=1")) {
                check(rows.next());
                stats=JsonParser.parseString(rows.getString(1)).getAsJsonObject();
            }
            var report=new Report(options,clock.instant().getEpochSecond(),stats);
            long n=report.lifetimeRounds-report.retainedRounds;
            long previousFinished=0, previousDue=0;
            try (var rows=st.executeQuery("SELECT n,body FROM samples ORDER BY n LIMIT "+(RETAINED+1))) {
                while (rows.next()) {
                    check(rows.getLong(1)==++n);
                    var round=JsonParser.parseString(rows.getString(2)).getAsJsonObject();
                    long start=number(round,"startedAt"), finish=number(round,"finishedAt");
                    if (start<previousFinished || finish<start || finish>report.asOf)
                        throw new Invalid("Journal clock is inconsistent. Check the server time.");
                    if (report.oldestRetainedAt==null) report.oldestRetainedAt=finish;
                    if (finish>=report.from && finish<report.untilExclusive)
                        report.record(n,round,previousDue>0?Math.max(0,start-previousDue):0);
                    previousFinished=finish;
                    previousDue=number(round,"retryAfter");
                }
            }
            check(n==report.lifetimeRounds && previousDue==report.retryAfter);
            report.finish(previousFinished);
            return report;
        }
    }

    static final class Times {
        private transient final List<Long> values=new ArrayList<>();
        int count;
        Long p50Ms,p95Ms,p99Ms,maxMs;
        void add(long ms) { values.add(ms); }
        long percentile(int rank) { return values.get((count*rank+99)/100-1); }
        void finish() {
            count=values.size();
            if (count==0) return;
            values.sort(Long::compareTo);
            p50Ms=percentile(50);
            p95Ms=percentile(95);
            p99Ms=percentile(99);
            maxMs=percentile(100);
        }
    }

    static class Usage {
        long requests;
        Long reportedCharge;
        void add(long calls,Long charge) {
            requests=Math.addExact(requests,calls);
            if (charge!=null) reportedCharge=Math.addExact(reportedCharge==null?0:reportedCharge,charge);
        }
    }
    static final class Provider extends Usage {
        int samples,queriedRounds,cleanRounds,failedRounds,noQueryRounds,missingTipRounds,lowerTipRounds;
        long recordedFailures;
        Double availabilityPct;
        final Times cleanRoundTime=new Times();
        final Map<Integer,Integer> lastHttpStatusCounts=new TreeMap<>();
        void include(JsonObject row,long calls,Long charge) {
            add(calls,charge);
            samples++;
            long failures=number(row,"failures"), ms=number(row,"elapsedMs");
            recordedFailures=Math.addExact(recordedFailures,failures);
            long status=row.has("httpStatus")?number(row,"httpStatus"):200;
            if (row.has("httpStatus")) lastHttpStatusCounts.merge(Math.toIntExact(status),1,Integer::sum);
            if (calls==0) { noQueryRounds++; return; }
            queriedRounds++;
            boolean tip=row.has("tip") && !row.get("tip").isJsonNull();
            if (!tip) missingTipRounds++;
            if (failures==0 && tip && status==200) {
                cleanRounds++;
                cleanRoundTime.add(ms);
            } else failedRounds++;
        }
        void finish() {
            availabilityPct=percent(cleanRounds,queriedRounds);
            cleanRoundTime.finish();
        }
    }

    static Double percent(int value,int total) {
        return total==0?null:Math.round(10000.0*value/total)/100.0;
    }

    static final class Chain {
        int accepted, exactTips, verifiedLag, gapRounds, overTwo, hashConflicts, backupRounds, acceptedWithBackup;
        long maxGap;
        Long lastCommonHeight;
        final Map<String,Integer> issues=new TreeMap<>();
        boolean include(JsonObject trace,Map<String,Provider> metrics,List<String> expected,Day day) {
            String issue=trace.has("issue")?trace.get("issue").getAsString():null;
            boolean ok=trace.has("common") && issue==null;
            if (issue!=null) {
                check(issue.matches("[A-Za-z0-9_]{1,120}"));
                issues.merge(issue,1,Integer::sum);
                if (issue.equals("HASH_CONFLICT")) hashConflicts++;
            }
            var pair=new LinkedHashSet<String>();
            for (var p:trace.getAsJsonArray("providers")) {
                String name=p.getAsString();
                check(expected.contains(name) && pair.add(name));
            }
            Map<String,Long> tips=new HashMap<>();
            Set<String> seen=new HashSet<>();
            for (var s:trace.getAsJsonArray("samples")) {
                var sample=s.getAsJsonObject();
                String name=sample.get("name").getAsString();
                check(expected.contains(name) && seen.add(name));
                long calls=number(sample,"requests");
                Long charge=sample.has("reportedCharge")?number(sample,"reportedCharge"):null;
                metrics.get(name).include(sample,calls,charge);
                day.add(name,calls,charge);
                if (sample.has("tip")) tips.put(name,number(sample.getAsJsonObject("tip"),"height"));
            }
            if (seen.contains("Blockchair")) {
                backupRounds++;
                if (ok) acceptedWithBackup++;
            }
            boolean conflict="HASH_CONFLICT".equals(issue);
            if (!trace.has("gap")) {
                check(!ok);
                return conflict;
            }
            long gap=number(trace,"gap");
            check(pair.size()==2 && tips.keySet().containsAll(pair));
            var names=pair.iterator();
            String a=names.next(),b=names.next();
            long left=tips.get(a),right=tips.get(b);
            check(gap==Math.abs(left-right));
            if (gap>0) {
                gapRounds++;
                maxGap=Math.max(maxGap,gap);
                if (gap>2) overTwo++;
                metrics.get(left<right?a:b).lowerTipRounds++;
            }
            if (ok) {
                lastCommonHeight=number(trace.getAsJsonObject("common"),"height");
                check(gap<=2 && lastCommonHeight==Math.min(left,right));
                accepted++;
                if (gap==0) exactTips++;
                else verifiedLag++;
            }
            return gap>0 || conflict;
        }
    }

    static final class Day {
        int rounds,successful,disagreements;
        long fchQueries,bchRequests;
        Long reportedCharge;
        final Map<String,Usage> providers=new LinkedHashMap<>();
        void add(String name,long calls,Long charge) {
            if (FCH.contains(name)) fchQueries=Math.addExact(fchQueries,calls);
            else bchRequests=Math.addExact(bchRequests,calls);
            if (charge!=null) reportedCharge=Math.addExact(reportedCharge==null?0:reportedCharge,charge);
            providers.computeIfAbsent(name,k->new Usage()).add(calls,charge);
        }
    }

    static final class OperationStats {
        final Times time=new Times();
        final Map<String,Integer> outcomes=new TreeMap<>();
        int failures;
        void add(long ms,String code) {
            time.add(ms);
            outcomes.merge(code,1,Integer::sum);
            if (!code.equals("OK")) failures++;
        }
    }
    record Event(long round,long finishedAt,String result,List<String> details) {}
    private static String label(JsonObject row,String key) {
        String value=row.get(key).getAsString();
        check(value.matches("[a-zA-Z0-9_]{1,120}"));
        return value;
    }

    static final class Report {
        final int schemaVersion=2;
        final boolean readOnly=true, tradingEnabled=false;
        final String mode,zone;
        final long asOf,from,untilExclusive,lifetimeRounds,lastSuccess,retryAfter;
        final int retainedRounds;
        final boolean frozen;
        Long oldestRetainedAt,latestRecordedAt,firstFinishedAt,lastFinishedAt;
        int rounds,successful,paused,frozenRounds,catchingUp,disagreements,lateStarts;
        long maxStartDelaySeconds;
        private transient long nextDueInWindow;
        Double successPct;
        final Times roundTime=new Times();
        final Chain fch=new Chain(),bch=new Chain();
        final Map<String,Provider> providers=new LinkedHashMap<>();
        final Map<String,Day> days=new TreeMap<>();
        final List<String> notes=new ArrayList<>();
        final Map<String,Map<String,OperationStats>> operations=new TreeMap<>();
        final Map<String,Integer> bchVerification=new TreeMap<>();
        final List<Event> events=new ArrayList<>();
        int legacyRounds;

        Report(Options o,long now,JsonObject stats) {
            mode=o.watch?"WATCH":"PROVIDERS";
            zone=o.zone.getId();
            asOf=now;
            if (o.day==null) {
                untilExclusive=asOf+1;
                from=untilExclusive-3600L*o.hours;
            } else {
                from=o.day.atStartOfDay(o.zone).toEpochSecond();
                untilExclusive=o.day.plusDays(1).atStartOfDay(o.zone).toEpochSecond();
                if (from>asOf || untilExclusive<=from) throw new Invalid("Select an existing calendar day.");
            }
            lifetimeRounds=number(stats,"rounds");
            retainedRounds=(int)Math.min(lifetimeRounds,RETAINED);
            lastSuccess=number(stats,"lastSuccess");
            retryAfter=number(stats,"retryAfter");
            check(stats.getAsJsonPrimitive("frozen").isBoolean());
            frozen=stats.get("frozen").getAsBoolean();
            for (var network:List.of(FCH,BCH)) for (String name:network) providers.put(name,new Provider());
        }

        private void detail(JsonObject trace,boolean isBch,List<String> details) {
            var names=isBch?BCH:FCH;
            boolean timed=trace.has("operations") && !trace.getAsJsonArray("operations").isEmpty();
            String chain=isBch?"BCH":"FCH";
            String verification=trace.has("verification")?label(trace,"verification"):null;
            if (isBch && verification!=null) bchVerification.merge(verification,1,Integer::sum);
            if (trace.has("issue")) details.add(chain+" "+(trace.has("failedOperation")?
                    label(trace,"failedOperation")+" ":"")+label(trace,"issue"));
            StringJoiner tips=new StringJoiner(", ");
            boolean backup=false;
            Map<String,Long> counts=new HashMap<>();
            for (var s:trace.getAsJsonArray("samples")) {
                var row=s.getAsJsonObject();
                String name=row.get("name").getAsString();
                check(names.contains(name));
                if (name.equals("Blockchair")) backup=true;
                counts.put(name,number(row,"requests"));
                if (row.has("tip")) tips.add(name+" "+number(row.getAsJsonObject("tip"),"height"));
                if (!timed && number(row,"failures")>0) details.add(name+" recorded failure");
            }
            if (timed) {
                for (var v:trace.getAsJsonArray("operations")) {
                    var call=v.getAsJsonObject();
                    String name=call.get("provider").getAsString();
                    check(counts.containsKey(name));
                    counts.merge(name,-1L,Long::sum);
                    String kind=label(call,"kind"), result=label(call,"result");
                    operations.computeIfAbsent(name,k->new TreeMap<>()).computeIfAbsent(kind,k->new OperationStats())
                            .add(number(call,"elapsedMs"),result);
                    if (!result.equals("OK")) details.add(name+" "+kind+" "+result);
                }
                check(counts.values().stream().allMatch(count->count==0));
            }
            if (backup) {
                String dropped=trace.has("replaced")?trace.get("replaced").getAsString():null;
                check(dropped==null || BCH.contains(dropped));
                details.add("Blockchair "+(trace.has("issue")?"failed":"accepted")+
                        (dropped==null?"":" in place of "+dropped));
            }
            long gap=trace.has("gap")?number(trace,"gap"):0;
            if (gap>0) details.add(chain+" gap "+gap+(verification==null?"":" "+verification));
            if ((gap>0 || trace.has("issue")) && tips.length()>0) details.add(tips.toString());
        }

        /** The monitor skipped this chain's providers this round: an empty trace marked NOT_DUE. */
        private static boolean notDue(JsonObject trace) {
            return trace.has("verification") && "NOT_DUE".equals(trace.get("verification").getAsString())
                    && trace.getAsJsonArray("providers").isEmpty() && trace.getAsJsonArray("samples").isEmpty()
                    && !trace.has("common") && !trace.has("issue");
        }

        void record(long n,JsonObject round,long delay) {
            long finish=number(round,"finishedAt");
            if (firstFinishedAt==null) firstFinishedAt=finish;
            lastFinishedAt=finish;
            nextDueInWindow=number(round,"retryAfter");
            maxStartDelaySeconds=Math.max(maxStartDelaySeconds,delay);
            if (delay>30) lateStarts++;
            String date=Instant.ofEpochSecond(finish).atZone(ZoneId.of(zone)).toLocalDate().toString();
            Day day=days.computeIfAbsent(date,d->new Day());
            String outcome=round.get("result").getAsString();
            check(RESULTS.contains(outcome));
            rounds++;
            day.rounds++;
            roundTime.add(number(round,"elapsedMs"));
            int previouslyAccepted=fch.accepted+bch.accepted;
            boolean left=fch.include(round.getAsJsonObject("fch"),providers,FCH,day);
            boolean right=bch.include(round.getAsJsonObject("bch"),providers,BCH,day);
            var details=new ArrayList<String>();
            var bchTrace=round.getAsJsonObject("bch");
            if (!bchTrace.has("operations") || bchTrace.getAsJsonArray("operations").isEmpty()) legacyRounds++;
            detail(round.getAsJsonObject("fch"),false,details);
            detail(bchTrace,true,details);
            if (delay>30) details.add("Late start by "+delay+" s");
            if (details.isEmpty() && outcome.equals("FROZEN")) details.add("Ledger freeze");
            if (!details.isEmpty() || outcome.equals("PAUSED")) events.add(new Event(n,finish,outcome,details));
            if (outcome.equals("PAUSED")) paused++;
            else if (outcome.equals("FROZEN")) frozenRounds++;
            else {
                check(outcome.equals("PROVIDERS_OK")==mode.equals("PROVIDERS"));
                // A chain whose scan was not due this round (BCH every 20 minutes) is not checked.
                check(fch.accepted+bch.accepted==previouslyAccepted+2-(notDue(bchTrace)?1:0));
                if (outcome.equals("CATCHING_UP")) catchingUp++;
                successful++;
                day.successful++;
            }
            // Same definition as Monitor.poll. Count a round once even when both chains differ.
            if (left || right || outcome.equals("FROZEN")) {
                disagreements++;
                day.disagreements++;
            }
        }

        void finish(long latest) {
            if (retainedRounds>0) latestRecordedAt=latest;
            if (frozen) notes.add("Journal frozen. Operator review is required.");
            if (rounds==0) notes.add("No recorded rounds in this window.");
            if (legacyRounds>0) notes.add(legacyRounds+" rounds lack per-operation details. Their original totals are included.");
            if (oldestRetainedAt!=null && oldestRetainedAt>from) notes.add(lifetimeRounds>retainedRounds
                    ?"Earlier rounds were pruned. The selected window may be incomplete."
                    :"Monitoring began inside or after this window. Only recorded rounds are counted.");
            if (untilExclusive>asOf+1) notes.add("This calendar day is still in progress.");
            if (lateStarts>0) notes.add("Some rounds started more than 30 seconds after the scheduled retry.");
            if (untilExclusive<=asOf && nextDueInWindow>0 && untilExclusive-1>nextDueInWindow+30)
                notes.add("The window ended over 30 seconds past the next scheduled start without another recorded result.");
            if (!frozen && retryAfter>0 && asOf>retryAfter+30)
                notes.add("No new result yet, over 30 seconds past the next scheduled start. Check the service.");
            if (rounds>0 && rounds<20) notes.add("Small sample. The 95th percentile can equal the maximum.");
            successPct=percent(successful,rounds);
            providers.values().forEach(Provider::finish);
            operations.values().forEach(byKind->byKind.values().forEach(op->op.time.finish()));
            roundTime.finish();
        }
    }
}
