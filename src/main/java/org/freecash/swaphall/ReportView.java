package org.freecash.swaphall;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import static org.freecash.swaphall.ProviderReport.*;

/** Shared tables for terminal output and a self-contained, script-free HTML file. */
final class ReportView {
    private static String show(Object v) { return v==null?"—":v.toString(); }
    private static String pct(Double v) { return v==null?"—":String.format(Locale.ROOT,"%.2f%%",v); }
    private static String time(Report r,Long epoch) {
        if (epoch==null || epoch==0) return "—";
        return DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss XXX",Locale.ROOT)
                .format(Instant.ofEpochSecond(epoch).atZone(ZoneId.of(r.zone)));
    }
    private static String title(Report r) { return r.mode.equals("WATCH")?"Dealer observation":"Provider checks"; }
    private static String window(Report r) {
        return time(r,r.from)+" to "+time(r,Math.min(r.untilExclusive-1,r.asOf))+" · "+r.zone;
    }
    private static String status(Report r) {
        return "Journal as of "+time(r,r.asOf)+"  ·  "+r.retainedRounds+" of "+r.lifetimeRounds+" rounds retained";
    }
    private static String span(Report r) {
        return "First and last results in range    "+time(r,r.firstFinishedAt)+"  /  "+time(r,r.lastFinishedAt);
    }
    private static String latest(Report r) {
        return "Latest journal result    "+time(r,r.latestRecordedAt)+"  ·  Last success    "+time(r,r.lastSuccess);
    }
    private static final List<String> guide=List.of(
            "Availability counts clean queried rounds with a tip and no recorded provider failure. A clean reply can still disagree with its peer.",
            "Skipped means a recorded sample with no query. Percentiles use the nearest rank of total query time per clean round in milliseconds. FCH excludes handshakes.",
            "Disagreements count rounds with a height gap or freeze once. Verified gaps of one or two blocks can pass. A ledger freeze can occur without a hash conflict.",
            "API counts and FAPI charge units come from completed rounds. A dash means unavailable. No projection, currency conversion or uptime estimate.");
    private static final class Table {
        final String heading;
        final List<String[]> rows=new ArrayList<>();
        Table(String heading,String... header) { this.heading=heading; rows.add(header); }
        void row(Object... values) { rows.add(Arrays.stream(values).map(ReportView::show).toArray(String[]::new)); }
    }
    private static List<Table> tables(Report r) {
        Table response=new Table("Availability and latency (ms)","Provider","Clean","Available","Skipped","p50","p95","p99","Max");
        Table usage=new Table("Provider usage","Provider","Requests","FAPI units","Failures","Lower tip","Last HTTP codes");
        r.providers.forEach((name,p)->{
            Times t=p.cleanRoundTime;
            response.row(name,p.cleanRounds+"/"+p.queriedRounds,pct(p.availabilityPct),p.noQueryRounds,
                    t.p50Ms,t.p95Ms,t.p99Ms,t.maxMs);
            StringJoiner codes=new StringJoiner(", ");
            p.lastHttpStatusCounts.forEach((code,n)->codes.add((code==0?"No response":code)+" × "+n));
            usage.row(name,p.requests,p.reportedCharge,p.recordedFailures,p.lowerTipRounds,codes.length()>0?codes:null);
        });
        Table chains=new Table("Agreement","Chain","Accepted","Exact","Verified lag","Gap >2","Max gap","Conflicts","Last agreed");
        Table issues=new Table("Recorded issues","Chain","Issue","Rounds");
        for (Chain c:List.of(r.fch,r.bch)) {
            String name=c==r.fch?"FCH":"BCH";
            chains.row(name,c.accepted,c.exactTips,c.verifiedLag,c.overTwo,c.maxGap,c.hashConflicts,c.lastCommonHeight);
            c.issues.forEach((issue,count)->issues.row(name,issue,count));
        }
        Table daily=new Table("Daily usage within the selected window","Day","Rounds","Passed","Disagreed","FCH queries","BCH calls","FAPI units");
        r.days.forEach((date,d)->daily.row(date,d.rounds,d.successful,d.disagreements,d.fchQueries,d.bchRequests,d.reportedCharge));
        Table details=new Table("Round outcomes","Passed","Catching up","Paused","Frozen","Late starts","Max delay (s)","BCH backup OK/used");
        details.row(r.successful,r.catchingUp,r.paused,r.frozenRounds,r.lateStarts,r.maxStartDelaySeconds,
                r.bch.acceptedWithBackup+"/"+r.bch.backupRounds);
        var all=new ArrayList<>(List.of(response,chains,usage,daily,details));
        if (!r.operations.isEmpty()) {
            Table latency=new Table("Time per request including failures (ms)","Provider","Operation","Calls","Failed","p50","p95","p99","Max");
            r.operations.forEach((name,kinds)->kinds.forEach((kind,op)->{
                var t=op.time;
                latency.row(name,kind,t.count,op.failures,t.p50Ms,t.p95Ms,t.p99Ms,t.maxMs);
            }));
            all.add(latency);
        }
        if (!r.bchVerification.isEmpty()) {
            Table paths=new Table("BCH verification methods","Method","Rounds");
            r.bchVerification.forEach(paths::row);
            all.add(paths);
        }
        if (issues.rows.size()>1) all.add(issues);
        if (!r.events.isEmpty()) {
            Table events=new Table("Abnormal rounds · latest "+Math.min(r.events.size(),30)+" of "+r.events.size()+
                    " (all in JSON)","Round","Completed","Outcome","Details");
            for (var event:r.events.subList(Math.max(r.events.size()-30,0),r.events.size())) {
                int i=0;
                for (String line:event.details()) {
                    boolean first=i++==0;
                    events.row(first?event.round():"",first?time(r,event.finishedAt()):"",first?event.result():"",line);
                }
            }
            all.add(events);
        }
        return all;
    }
    static String text(Report r) {
        var out=new StringBuilder("SwapHall  /  "+title(r)+"  /  Read-only\n"+window(r)+"\n");
        out.append(status(r)).append('\n').append(latest(r)).append('\n').append(span(r)).append('\n');
        for (String msg:r.notes) out.append("! ").append(msg).append('\n');
        out.append("\n").append(r.rounds).append(" rounds  ·  ").append(pct(r.successPct)).append(" passed  ·  ")
                .append(r.disagreements).append(" disagreements  ·  Round p95 (ms)  ").append(show(r.roundTime.p95Ms)).append('\n');
        for (var table:tables(r)) {
            out.append('\n').append(table.heading).append('\n');
            int[] width=new int[table.rows.get(0).length];
            for (var row:table.rows) for (int i=0;i<width.length;i++) width[i]=Math.max(width[i],row[i].length());
            for (var row:table.rows) {
                for (int i=0;i<width.length;i++) {
                    String pad=" ".repeat(width[i]-row[i].length());
                    out.append(i==0?row[i]+pad:"  "+pad+row[i]);
                }
                out.append('\n');
            }
        }
        out.append('\n');
        for (String line:guide) out.append(line).append('\n');
        return out.toString();
    }
    private static String escape(String s) {
        return s.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;");
    }

    static String html(Report r) {
        var out=new StringBuilder("""
                <!doctype html>
                <html lang="en"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width,initial-scale=1">
                <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'">
                <title>SwapHall · Monitoring report</title>
                <style>
                *{box-sizing:border-box}body{margin:0;background:#f3f6f9;color:#152e45;font:15px/1.45 system-ui,sans-serif;font-variant-numeric:tabular-nums}
                main{max-width:1080px;margin:auto;padding:30px 18px}header{background:#102d43;color:#f1faff;padding:28px;border-radius:16px}
                small{letter-spacing:.13em;text-transform:uppercase;font-weight:650;color:#9ae4d9}h1{margin:15px 0 4px;font-size:30px}
                .metrics{display:grid;grid-template-columns:repeat(4,1fr);margin-top:25px;gap:16px;color:#bad3e7}
                strong{display:block;color:white;font-size:26px}aside{background:#fff4d8;color:#794800;padding:12px 18px;border-left:4px solid #eda835;margin-top:12px}
                section{background:white;border:1px solid #dce5eb;border-radius:12px;padding:20px;margin:16px 0;overflow:auto;break-inside:avoid}
                h2{margin:0 0 12px;font-size:17px}table{border-collapse:collapse;width:100%;font-size:14px}th,td{text-align:right;white-space:nowrap;padding:9px;border-bottom:1px solid #e7edf1}
                th{color:#516879;background:#f4f8fa;font-weight:600}th:first-child,td:first-child{text-align:left}
                .bar{display:grid;grid-template-columns:10em 1fr 6em;gap:12px;align-items:center;font-size:14px;margin:12px 0}
                .bar div{background:#edf3f6;border-radius:4px}.bar i{display:block;background:#00867b;height:13px;border-radius:4px}
                .bar span:last-child{text-align:right}p{margin:6px 0;color:#50657a;font-size:13px}
                @media(max-width:680px){.metrics{grid-template-columns:1fr 1fr}header{padding:18px}.bar{font-size:12px;gap:5px}}
                @media print{body{background:white}header{print-color-adjust:exact}main{padding:0}td,th{padding:6px;font-size:11px}}
                </style></head><body><main><header><small>SwapHall / FCH + BCH / Read-only</small>
                """);
        out.append("<h1>").append(title(r)).append("</h1>").append(escape(window(r))).append("<div class=metrics>")
                .append("<div>Rounds<strong>").append(r.rounds).append("</strong></div>")
                .append("<div>Passed<strong>").append(pct(r.successPct)).append("</strong></div>")
                .append("<div>Disagreements<strong>").append(r.disagreements).append("</strong></div>")
                .append("<div>Round p95 (ms)<strong>").append(show(r.roundTime.p95Ms)).append("</strong></div></div></header>");
        for (var msg:r.notes) out.append("<aside>").append(escape(msg)).append("</aside>");
        out.append("<section><h2>95th percentile of query time per clean round</h2>");
        long max=r.providers.values().stream().map(p->p.cleanRoundTime.p95Ms).filter(Objects::nonNull)
                .mapToLong(Long::longValue).max().orElse(0);
        r.providers.forEach((name,p)->{
            Long value=p.cleanRoundTime.p95Ms;
            double width=value==null || max==0?0:100.0*value/max;
            out.append("<div class=bar><span>").append(escape(name)).append("</span><div><i style=\"width:")
                    .append(width).append("%\"></i></div><span>").append(value==null?"—":value+" ms").append("</span></div>");
        });
        out.append("<p>FCH timing covers BASE queries only. A dash indicates no clean observation.</p></section>");
        for (var table:tables(r)) {
            out.append("<section><h2>").append(escape(table.heading)).append("</h2><table>");
            for (int i=0;i<table.rows.size();i++) {
                out.append("<tr>");
                String tag=i==0?"th":"td";
                for (var cell:table.rows.get(i))
                    out.append('<').append(tag).append('>').append(escape(cell)).append("</").append(tag).append('>');
                out.append("</tr>");
            }
            out.append("</table></section>");
        }
        out.append("<footer><h2>Reading this report</h2>");
        for (String line:guide) out.append("<p>").append(escape(line)).append("</p>");
        for (String line:List.of(status(r),span(r),latest(r))) out.append("<p>").append(escape(line)).append("</p>");
        return out.append("</footer></main></body></html>\n").toString();
    }
}
