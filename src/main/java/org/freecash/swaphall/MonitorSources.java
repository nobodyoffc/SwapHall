package org.freecash.swaphall;

import com.google.gson.JsonObject;
import java.util.*;
import java.util.concurrent.*;
import static org.freecash.swaphall.Model.*;
import static org.freecash.swaphall.BchCheck.*;

/** Per-round transports. The task pool has two coordinators and two pairs of tip readers. */
final class MonitorSources {
    record Chain(Head common,Window window) {}
    record Sample(String name,int requests,long elapsedMs,Long reportedCharge,Integer httpStatus,
                  Head tip,int failures) {}
    static final class Trace {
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
            check=new FchCheck(host,client);
        }
        Head head() throws Exception {
            try { return tip=check.block(null); }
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
            Head cutoff=common(left,right,trace,
                    h->(left.height()>right.height()?a:b).check.block(h));
            return range(after,cutoff,FchHistory.MAX_BLOCKS,
                    end->new FchHistory(a.client,b.client,end).read(after,addresses));
        } finally {
            trace.samples.add(a.sample());
            trace.samples.add(b.sample());
        }
    }

    // Each provider has a separate HTTP budget and independent counters. No URLs or keys are logged.
    private static final class Peer {
        final String name;
        final Get http;
        int requests, failures;
        long nanos;
        Head tip;
        Peer(String name,Get http) { this.name=name; this.http=http; }
        JsonObject read(String url) throws Exception {
            long begin=System.nanoTime();
            requests++;
            try {
                var obj=http.read(url);
                if (url.equals(BOOK)) {
                    var n=obj.getAsJsonObject("backend");
                    tip=new Head(number(n,"blocks"),n.get("bestBlockHash").getAsString());
                } else if (url.equals(ACTOR+"blockchain/getBlockchainInfo")) {
                    tip=new Head(number(obj,"blocks"),obj.get("bestblockhash").getAsString());
                } else if (url.equals(CHAIR+"stats")) {
                    var n=data(obj);
                    tip=new Head(number(n,"best_block_height"),n.get("best_block_hash").getAsString());
                }
                return obj;
            } catch (Exception e) { failures++; throw e; }
            finally { nanos+=System.nanoTime()-begin; }
        }
        Sample sample() {
            return new Sample(name,requests,nanos/1_000_000,null,http instanceof Http h?h.lastStatus:null,tip,failures);
        }
    }

    static Chain bch(ExecutorService pool,Head after,Set<String> watches,Trace trace,
                     Get book,Get actor,Get backup) throws Exception {
        Peer a=new Peer("BCHBlockExplorer",book), b=new Peer("ActorForth",actor), c=new Peer("Blockchair",backup);
        String actorTip=ACTOR+"blockchain/getBlockchainInfo";
        var first=pool.submit(()->a.read(BOOK));
        var second=pool.submit(()->b.read(actorTip));
        Get prefetched=url->{
            if (url.equals(BOOK)) return get(first);
            if (url.equals(actorTip)) return get(second);
            return (url.startsWith(BOOK)?a:url.startsWith(ACTOR)?b:c).read(url);
        };
        try {
            return BchProviders.verified(prefetched,p->{
                trace.providers=p.names();
                trace.gap=null;
                trace.common=null;
                List<Head> pair=p.heads();
                Head cutoff=common(pair.get(0),pair.get(1),trace,
                        h->BchHistory.checkedBlock(p,h,Set.of(),new HashMap<>()).head());
                return range(after,cutoff,BchHistory.MAX_BLOCKS,
                        end->new BchHistory(prefetched,end).readPair(p,after,watches));
            });
        } finally {
            // A rejected first response must not leave an outstanding read across rounds.
            for (var f:List.of(first,second)) try { f.get(); } catch (ExecutionException ignored) {}
            trace.samples.add(a.sample());
            trace.samples.add(b.sample());
            if (c.requests>0) trace.samples.add(c.sample());
        }
    }
}
