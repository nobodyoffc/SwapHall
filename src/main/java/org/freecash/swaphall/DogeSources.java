package org.freecash.swaphall;

import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.function.Function;
import static org.freecash.swaphall.MonitorSources.*;
import static org.freecash.swaphall.Model.*;

/**
 * One pair's DOGE operators between rounds. Two read each round, over connections kept from the round
 * before. An operator that fails or is stuck rests, and the next one in the list takes its place. When
 * two working operators disagree, nobody is replaced: the round pauses.
 */
final class DogeSources implements AutoCloseable {
    static final long REST=600, MAX_REST=6*3600;
    private final List<DogeHistory.Operator> all;
    private final Function<DogeHistory.Operator,BchElectrum> opener;
    private final Map<String,BchElectrum> open=new HashMap<>();
    private final Map<String,Long> rests=new HashMap<>();
    private final Map<String,Integer> strikes=new HashMap<>();

    DogeSources(List<DogeHistory.Operator> all,Function<DogeHistory.Operator,BchElectrum> opener) {
        require(all.size()>=2,"Two DOGE operators are needed");
        this.all=List.copyOf(all);
        this.opener=opener;
    }

    /** The two operators to read now: in the list's order, a resting one only if there is no other. */
    synchronized List<DogeHistory.Operator> pair(long now) {
        var order=new ArrayList<>(all);
        order.sort(Comparator.comparingLong(o->{ long until=rests.getOrDefault(o.name(),0L); return until>now?until:0; }));
        return List.copyOf(order.subList(0,2));
    }

    synchronized Chain read(ExecutorService pool,Head after,Set<String> watches,Trace trace,long now) throws Exception {
        var two=pair(now);
        var names=two.stream().map(DogeHistory.Operator::name).toList();
        BchElectrum a=connection(two.get(0)), b=connection(two.get(1));
        a.round();
        b.round();
        try {
            var out=doge(pool,after,watches,trace,names,a,b);
            names.forEach(n->{ strikes.remove(n); rests.remove(n); });
            return out;
        } catch (Exception e) {
            // What a broken-off round left unread must not answer the next one.
            a.close();
            b.close();
            if (e instanceof Lag) {
                Head one=trace.samples.get(0).tip(), other=trace.samples.get(1).tip();
                rest(names.get(one.height()<other.height()?0:1),now);
            } else if ((a.failureCode==null)!=(b.failureCode==null)) rest(names.get(a.failureCode!=null?0:1),now);
            // Both failed at once: more likely this server's own connection than theirs.
            throw e;
        }
    }
    private BchElectrum connection(DogeHistory.Operator o) { return open.computeIfAbsent(o.name(),k->opener.apply(o)); }
    private void rest(String name,long now) {
        int n=strikes.merge(name,1,Integer::sum);
        rests.put(name,now+Math.min(MAX_REST,REST<<Math.min(n-1,6)));
    }
    @Override public synchronized void close() { open.values().forEach(BchElectrum::close); }
}
