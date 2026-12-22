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

    // Never advance a checkpoint from a tip alone. An unchanged hash is a quiet window.
    static Chain range(Head after,Head common,int limit,Reader source) throws Exception {
        if (after==null) return new Chain(common,null);
        if (common.height()<after.height()) throw new Behind();
        if (common.height()==after.height()) {
            if (!common.equals(after)) throw new Fork();
            return new Chain(common,new Window(after,after,List.of()));
        }
        long end=after.height()+Math.min(limit,common.height()-after.height());
        Window window=source.read(end);
        window.verify(after);
        require(window.tip().height()==end,"Wrong scanned height");
        if (end==common.height() && !common.equals(window.tip())) throw new Conflict();
        return new Chain(common,window);
    }
    interface Reader { Window read(long end) throws Exception; }

    private static final class FchPeer {
        final String host;
        ReadSession.Metered client;
        FchCheck check;
        Head tip;
        int failures;
        FchPeer(String host) { this.host=host; }
        void open(ReadSession session) throws Exception {
            client=session.connect("fudp://"+host+":8500",8);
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
            return range(after,cutoff,FchHistory.MAX_BLOCKS,
                    end->new FchHistory(a.client,b.client,end).read(after,addresses));
        } finally {
            if (a.client!=null) trace.operations.addAll(a.client.operations);
            if (b.client!=null) trace.operations.addAll(b.client.operations);
            trace.samples.add(a.sample());
            trace.samples.add(b.sample());
        }
    }

    static Chain bch(ExecutorService pool,Head after,Set<String> watches,Trace trace,
                     Get book,Get actor,Get backup) throws Exception {
        return new BchMonitor(trace,book,actor,backup).read(pool,after,watches);
    }
}
