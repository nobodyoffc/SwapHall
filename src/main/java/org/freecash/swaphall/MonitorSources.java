package org.freecash.swaphall;

import java.util.*;
import java.util.concurrent.*;
import static org.freecash.swaphall.Model.*;
import static org.freecash.swaphall.BchCheck.*;

/** Per-round transports. The task pool has two coordinators and two pairs of tip readers. */
final class MonitorSources {
    record Chain(Head common,Window window) {}
    record Sample(String name,int requests,long elapsedMs,Long reportedCharge,Integer httpStatus,
                  Head tip,int failures) {}
    record Operation(String provider,String kind,long elapsedMs,Integer httpStatus,String result) {}
    static final class Trace {
        final List<Operation> operations=new ArrayList<>();
        String replaced, verification, failureCode, failedOperation;
        final List<Sample> samples=new ArrayList<>();
        List<String> providers=List.of();
        Long gap;
        Head common;
        String issue;
        /** FCH records whose block label named another block at that height; proven by Merkle root. */
        Integer staleLabels;
        /** Blocks a short reorganization replaced, dropped from the ledger in this round. */
        Ledger.Rollback rolledBack;
    }
    static final class Conflict extends Exception {}
    static final class Lag extends Exception {}
    static final class Behind extends Exception {}

    @FunctionalInterface interface Check { Head at(long height) throws Exception; }
    static Head common(Head a, Head b, Trace trace, Check verify) throws Exception {
        long gap=Math.abs(a.height()-b.height());
        trace.gap=gap;
        if (gap>2) throw new Lag();
        Head lower=a.height()<=b.height()?a:b;
        if (gap==0 ? !a.equals(b) : !lower.equals(verify.at(lower.height()))) throw new Conflict();
        trace.common=lower;
        return lower;
    }

    private static <T> T get(Future<T> f) throws Exception {
        try { return f.get(); }
        catch (ExecutionException e) {
            if (e.getCause() instanceof Exception ex) throw ex;
            throw e;
        }
    }

    /** Consecutive windows read in one round while catching up. */
    static final int FCH_WINDOWS=10, BCH_WINDOWS=1;
    /** FAPI queries per peer and round: tip, header and one window, then three per further window. */
    static final int FCH_QUERIES=8+3*(FCH_WINDOWS-1);

    // Never advance a checkpoint from a tip alone. An unchanged hash is a quiet window.
    // While behind, read up to `windows` consecutive windows of at most `limit` blocks each and
    // join them; each window is verified from the tip of the one before. If a later window cannot
    // be read, keep the verified windows before it; a conflict or fork always stops the round.
    static Chain range(Head after,Head common,int limit,int windows,Reader source) throws Exception {
        require(limit>0 && windows>0,"Invalid scan range");
        if (after==null) return new Chain(common,null);
        if (common.height()<after.height()) throw new Behind();
        if (common.height()==after.height()) {
            if (!common.equals(after)) throw new Fork();
            return new Chain(common,new Window(after,after,List.of()));
        }
        Head at=after;
        List<Frame> frames=new ArrayList<>();
        for (int n=0;n<windows && at.height()<common.height();n++) {
            long end=at.height()+Math.min(limit,common.height()-at.height());
            Window window;
            try { window=source.read(at,end); }
            catch (Fork | Conflict | BlockConflict | Behind e) { throw e; }
            catch (Exception e) {
                if (n==0) throw e;
                break;
            }
            window.verify(at);
            require(window.tip().height()==end,"Wrong scanned height");
            frames.addAll(window.frames());
            at=window.tip();
        }
        if (at.height()==common.height() && !common.equals(at)) throw new Conflict();
        Window joined=new Window(after,at,frames);
        joined.verify(after);
        return new Chain(common,joined);
    }
    interface Reader { Window read(Head from,long end) throws Exception; }

    private static final class FchPeer {
        final String host;
        ReadSession.Metered client;
        FchCheck check;
        Head tip;
        int failures;
        FchPeer(String host) { this.host=host; }
        void open(ReadSession session) throws Exception {
            client=session.connect("fudp://"+host+":8500",FCH_QUERIES);
            client.monitorHost=host;
            check=new FchCheck(host,client);
        }
        Head head() throws Exception {
            try { client.phase="TIP"; return tip=check.block(null); }
            catch (Exception e) { failures++; throw e; }
        }
        Sample sample() {
            if (client==null) return new Sample(host,0,0,null,null,null,1);
            return new Sample(host,client.queries,client.queryNanos/1_000_000,client.reportedCharge,null,
                    tip,Math.max(failures,client.failedQueries));
        }
    }

    static Chain fch(ExecutorService pool,Head after,Set<String> addresses,Trace trace) throws Exception {
        FchPeer a=new FchPeer("fapi.freecash.org"), b=new FchPeer("fapi.cid.cash");
        trace.providers=List.of(a.host,b.host);
        try (var session=new ReadSession()) {
            // Bootstrap once per peer, then issue the two independent BASE tip queries concurrently.
            a.open(session);
            b.open(session);
            FchHistory.distinct(a.client,b.client);
            Future<Head> l=pool.submit(a::head), r=pool.submit(b::head);
            Head left,right;
            try { left=get(l); }
            finally { right=get(r); }
            a.client.phase=b.client.phase="HEADER";
            Head cutoff=common(left,right,trace,
                    h->(left.height()>right.height()?a:b).check.block(h));
            a.client.phase=b.client.phase="BLOCK";
            return range(after,cutoff,FchHistory.MAX_BLOCKS,FCH_WINDOWS,(from,end)->{
                var history=new FchHistory(a.client,b.client,end);
                try { return history.read(from,addresses); }
                finally {
                    if (history.staleLabels>0)
                        trace.staleLabels=(trace.staleLabels==null?0:trace.staleLabels)+history.staleLabels;
                }
            });
        } finally {
            if (a.client!=null) trace.operations.addAll(a.client.operations);
            if (b.client!=null) trace.operations.addAll(b.client.operations);
            trace.samples.add(a.sample());
            trace.samples.add(b.sample());
        }
    }

    /** The FCH blocks from..to that both peers report, proven by their header hashes and links. */
    static List<Head> fchHeads(long from,long to) throws Exception {
        try (var session=new ReadSession()) {
            var a=session.connect("fudp://fapi.freecash.org:8500",2);
            var b=session.connect("fudp://fapi.cid.cash:8500",2);
            FchHistory.distinct(a,b);
            return agreed(FchHistory.heads(a,from,to),FchHistory.heads(b,from,to));
        }
    }
    /** The same for BCH: ActorForth's blocks checked against the first source. No stand-in here. */
    static List<Head> bchHeads(String firstRoot,Get first,Get actor,long from,long to) throws Exception {
        return BchProviders.verified(firstRoot,url->url.startsWith(ACTOR)?actor.read(url):first.read(url),p->{
            require(!p.chair(),"A reorganization needs both usual BCH sources");
            List<Head> heads=new ArrayList<>();
            for (long h=from;h<=to;h++) {
                var block=BchHistory.checkedBlock(p,h,Set.of(),new HashMap<>());
                if (!heads.isEmpty() && !block.previous().equals(heads.get(heads.size()-1).hash())) throw new Conflict();
                heads.add(block.head());
            }
            return heads;
        });
    }
    /** The times of consecutive BCH blocks that both usual sources agree on. */
    static List<Long> bchTimes(String firstRoot,Get first,Get actor,long from,long to) throws Exception {
        return BchProviders.verified(firstRoot,url->url.startsWith(ACTOR)?actor.read(url):first.read(url),p->{
            require(!p.chair(),"Both usual BCH sources are needed");
            List<Long> times=new ArrayList<>();
            for (long h=from;h<=to;h++) times.add(BchHistory.checkedBlock(p,h,Set.of(),new HashMap<>()).time());
            return times;
        });
    }
    static final int DOGE_WINDOWS=5;
    /** Requests per operator and round: headers, six addresses in each window, and the payments found. */
    static final int DOGE_QUERIES=1500;

    static List<DogeHistory.Operator> dogeOperators() { return DogeHistory.operators(System.getenv("DOGE_ELECTRUM_SERVERS")); }
    static List<Head> dogeHeads(long from,long to) throws Exception {
        var two=dogeOperators();
        try (var a=DogeHistory.open(two.get(0),DOGE_QUERIES);var b=DogeHistory.open(two.get(1),DOGE_QUERIES)) {
            return agreed(DogeHistory.heads(a,from,to),DogeHistory.heads(b,from,to));
        }
    }

    /** One DOGE round over two operators' servers. */
    static Chain doge(ExecutorService pool,Head after,Set<String> watches,Trace trace,
                      List<String> names,BchElectrum a,BchElectrum b) throws Exception {
        trace.providers=names;
        long[] nanos=new long[2];
        Head[] tips=new Head[2];
        boolean ok=false;
        try {
            Future<Head> l=pool.submit(()->timedTip(a,nanos,0)), r=pool.submit(()->timedTip(b,nanos,1));
            try { tips[0]=get(l); }
            finally { tips[1]=get(r); }
            Head cutoff=common(tips[0],tips[1],trace,h->DogeHistory.at(tips[0].height()>tips[1].height()?a:b,h));
            var result=range(after,cutoff,DogeHistory.MAX_BLOCKS,DOGE_WINDOWS,
                    (from,end)->new DogeHistory(a,b,end).read(from,watches));
            ok=true;
            return result;
        } finally {
            for (int i=0;i<2;i++) {
                var e=i==0?a:b;
                trace.samples.add(new Sample(names.get(i),e.requests,nanos[i]/1_000_000,null,null,tips[i],
                        ok || tips[i]!=null && e.failureCode==null?0:1));
                if (!ok && trace.failureCode==null && e.failureCode!=null) {
                    trace.failureCode="DOGE_"+e.failureCode;
                    trace.failedOperation=names.get(i);
                }
            }
        }
    }
    private static Head timedTip(BchElectrum e,long[] nanos,int i) throws Exception {
        long begin=System.nanoTime();
        try { return DogeHistory.tip(e); }
        finally { nanos[i]=System.nanoTime()-begin; }
    }

    static List<Head> agreed(List<Head> a,List<Head> b) throws Conflict {
        if (!a.equals(b)) throw new Conflict();
        return a;
    }

    static Chain bch(ExecutorService pool,Head after,Set<String> watches,Trace trace,
                     Get book,Get actor,Get backup) throws Exception {
        return bch(pool,after,watches,trace,BOOK,book,actor,backup);
    }
    static Chain bch(ExecutorService pool,Head after,Set<String> watches,Trace trace,
                     String firstRoot,Get first,Get actor,Get backup) throws Exception {
        return new BchMonitor(trace,firstRoot,first,actor,backup).read(pool,after,watches);
    }
}
