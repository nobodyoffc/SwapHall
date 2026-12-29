package org.freecash.swaphall;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.freecash.swaphall.Model.*;

/** Explicit, bounded read-only backfill. Never starts a listener or schedules a second round. */
final class Observation {
    private Observation() {}

    static void validate(Tips tips,long fch,long bch) {
        require(fch>=tips.fch().height() && fch-tips.fch().height()<=FchHistory.MAX_BLOCKS,
                "FCH range must cover 0 to 6 new blocks");
        require(bch>=tips.bch().height() && bch-tips.bch().height()<=BchHistory.MAX_BLOCKS,
                "BCH range must cover 0 to 3 new blocks");
    }

    static boolean run(Config c,Path file,long fch,long bch) throws Exception {
        require(c.quote()==Network.BCH,"This command reads the FCH/BCH pair only");
        for (Dealer d:c.dealers()) require(RegistrationCheck.pairedAddresses(d),"FCH and BCH role keys differ");
        long start=System.nanoTime();
        Map<String,Object> report=new LinkedHashMap<>();
        report.put("mode","READ_ONLY_HISTORY");
        report.put("tradingEnabled",false);
        var http=new BchCheck.Http(16,16,12);
        var peers=new ArrayList<ReadSession.Metered>();
        try (Ledger db=new Ledger(file,c,true)) {
            Tips previous=db.status().tips();
            validate(previous,fch,bch);
            report.put("previous",previous);
            report.put("through",Map.of("FCH",fch,"BCH",bch));
            Source freecash=(after,watches)->{
                try (var session=new ReadSession()) {
                    for (String host:List.of("fapi.freecash.org","fapi.cid.cash"))
                        peers.add(session.connect("fudp://"+host+":8500",8));
                    return new FchHistory(peers.get(0),peers.get(1),fch).read(after,watches);
                }
            };
            BchHistory bitcoinCash=new BchHistory(http,bch);
            Status status=new HallScanner(db,freecash,bitcoinCash).scan(true);
            report.put("status",status);
            report.put("bchProviders",bitcoinCash.providers());
            report.put("bchBlockExplorerRequests",http.bookRequests);
            if (http.unavailableHost!=null) {
                report.put("unavailableProvider",http.unavailableHost);
                report.put("unavailableStatus",http.unavailableStatus);
            }
            report.put("blockchairRequests",http.chairRequests);
            report.put("actorForthRequests",http.actorRequests);
            if (http.lastProvider!=null && http.lastStatus!=200) {
                report.put("provider",http.lastProvider);
                report.put("httpStatus",http.lastStatus);
            }
            report.put("fapiSearches",peers.stream().mapToInt(p->p.queries).sum());
            report.put("reportedCharge",peers.stream().mapToLong(p->p.reportedCharge).sum());
            report.put("elapsedMs",TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start));
            if (status.coverage()==Coverage.COMPLETE) {
                report.put("dealers",db.listings());
                Map<String,Page> pages=new TreeMap<>();
                for (Dealer d:c.dealers()) pages.put(d.sid(),db.page(d.sid(),0,100,false));
                report.put("firstHistoryPages",pages);
            }
            System.out.println(JSON.toJson(report));
            return status.coverage()==Coverage.COMPLETE;
        }
    }
}
