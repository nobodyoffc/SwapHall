package org.freecash.swaphall;

import com.google.gson.reflect.TypeToken;
import data.feipData.ServiceHistory;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;

import static org.freecash.swaphall.Model.*;

/**
 * What each dealer of one pair owes its hall (FBSP2V6, "Hall fees"). Computed from the hall's own ledger,
 * the bytes of the dealers' transactions and the published services. It keeps a file of its own, so the
 * ledger stays as it is; all but three things in it are read again if it is lost: for how long the hall has
 * served, when it froze, and under which ID a renamed DOGE payment was first mined.
 *
 * Nothing here may hold up a swap. What can't be read leaves the last result standing, and a dealer is
 * overdue only when nothing is in doubt.
 */
final class FeeBook implements AutoCloseable {
    /** What the book reads outside the ledger. */
    interface Source extends AutoCloseable {
        /** A mined transaction's bytes. The book checks that they hash to the ID. */
        byte[] tx(Network n,String txid) throws Exception;
        /** A service's history, the same on both FCH sources. */
        List<ServiceHistory> history(String sid) throws Exception;
        /** Whether a transaction that pays this dealer address is in a block. */
        boolean mined(Network n,String txid,String address) throws Exception;
        @Override default void close() {}
    }

    static final long GRACE=259_200;
    /** Published services are read again this often, and a failure after {@link #RETRY}. Changes wait a day, so this is soon enough. */
    static final long REFRESH=3600, RETRY=600, TOO_OLD=3*3600;
    /** Transactions read in one round while catching up. */
    private static final int READS=40;

    /** A dealer's transaction: what it spent and, by position, what it paid. */
    record Spend(List<String> coins,List<Long> amounts,List<String> scripts) {}
    /** One fee debt. {@code minimum}: the one that counts, null if none. {@code dueTime}: null unless due or overdue. */
    record Debt(long earned,long payable,long paid,Long minimum,String state,Long dueTime,long nextNumber,String lastPayment) {}
    /** What may still be paid in one coin: {@code open} adds what the swaps not seen as paid yet would earn. */
    record Left(long owner,long openOwner,Map<String,Long> halls,Map<String,Long> openHalls,Map<String,Long> next,long nextOwner) {}
    record Account(Map<Network,Map<String,Debt>> debts,Map<Network,Left> left,List<ServiceHistory> revisions,boolean overdue) {}
    /** {@code certain}: everything up to these tips was read. */
    record Snapshot(Tips tips,boolean certain,Map<String,Account> dealers,Map<String,List<ServiceHistory>> halls) {}

    private final Connection db;
    private final Ledger ledger;
    private final Config config;
    private final java.util.function.Supplier<Source> source;
    /** The longest pause between two rounds that still counts as serving. */
    private final long pause;
    private volatile Snapshot snapshot;
    private final Map<String,Spend> spends=new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String,List<ServiceHistory>> histories=new HashMap<>();
    private long read=Long.MIN_VALUE, tried=Long.MIN_VALUE;
    private final Map<Long,Long> heights=new HashMap<>();

    FeeBook(Path file,Ledger ledger,java.util.function.Supplier<Source> source,long pause) throws SQLException {
        this.ledger=ledger;
        this.config=ledger.config();
        this.source=source;
        this.pause=pause;
        db=DriverManager.getConnection("jdbc:sqlite:"+file.toAbsolutePath());
        try (Statement s=db.createStatement()) {
            s.execute("PRAGMA journal_mode=WAL");
            s.execute("PRAGMA synchronous=FULL");
            s.execute("CREATE TABLE IF NOT EXISTS spends(net TEXT,txid TEXT,body TEXT NOT NULL,PRIMARY KEY(net,txid))");
            s.execute("CREATE TABLE IF NOT EXISTS services(sid TEXT PRIMARY KEY,time INTEGER,body TEXT NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS served(start INTEGER PRIMARY KEY,stop INTEGER NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS held(start INTEGER PRIMARY KEY,stop INTEGER NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS renamed(id TEXT PRIMARY KEY,first TEXT NOT NULL)");
            try (var r=s.executeQuery("SELECT net,txid,body FROM spends")) {
                while (r.next()) spends.put(r.getString(1)+"|"+r.getString(2),JSON.fromJson(r.getString(3),Spend.class));
            }
            try (var r=s.executeQuery("SELECT sid,time,body FROM services")) {
                while (r.next()) {
                    histories.put(r.getString(1),JSON.fromJson(r.getString(3),new TypeToken<List<ServiceHistory>>(){}.getType()));
                    read=read==Long.MIN_VALUE?r.getLong(2):Math.min(read,r.getLong(2));
                }
            }
        } catch (SQLException | RuntimeException e) { db.close(); throw e; }
    }

    Snapshot snapshot() { return snapshot; }
    /** Dealers to leave out of the lists. Empty while nothing was computed yet. */
    Set<String> overdue() {
        var s=snapshot;
        if (s==null) return Set.of();
        Set<String> out=new HashSet<>();
        s.dealers().forEach((sid,a)->{ if (a.overdue()) out.add(sid); });
        return out;
    }

    /** Once after each round. Only time in which the hall served counts against a dealer. */
    synchronized void update(boolean serving,long now) throws Exception {
        if (!serving) return;
        serve(now);
        boolean complete;
        Exception failed=null;
        try (var source=this.source.get()) {
        try { complete=readSpends(source); }
        catch (Exception e) { complete=false; failed=e; }
        if (now-read>=REFRESH || !named()) {
            if (tried==Long.MIN_VALUE || now-tried>=RETRY) {
                tried=now;
                try { readServices(source,now); tried=Long.MIN_VALUE; }
                catch (Exception e) { failed=e; }
            }
        }
        }
        if (named()) snapshot=compute(complete && now-read<TOO_OLD,now);
        if (failed!=null) throw failed;
    }

    private void serve(long now) throws SQLException {
        try (var p=db.prepareStatement("UPDATE served SET stop=? WHERE start=(SELECT MAX(start) FROM served) AND stop<=? AND stop>=?")) {
            p.setLong(1,now); p.setLong(2,now); p.setLong(3,now-pause);
            if (p.executeUpdate()==1) return;
        }
        // A clock set back would overlap what is counted already.
        write("INSERT INTO served SELECT ?,? WHERE NOT EXISTS(SELECT 1 FROM served WHERE stop>=?)",now,now,now);
    }
    /**
     * The pair froze. A reorganization that took a recorded payment away always freezes it, and its dealer may
     * still be settling the loss when the hall reads on. The hall can't see that, so it leaves out the three days
     * a dealer has for it (FBSP1V6, "Reorganizations and frozen pairs"). Said again without having served since,
     * as after a restart, it is the same freeze.
     */
    synchronized void froze(long now) throws SQLException {
        long stop=Math.addExact(now,GRACE);
        // One stretch for freezes that overlap, so no second is left out twice.
        write("UPDATE held SET stop=? WHERE stop>=? AND start<=? AND start<(SELECT MAX(stop) FROM served)",stop,now,now);
        write("INSERT INTO held SELECT ?,? WHERE NOT EXISTS(SELECT 1 FROM held WHERE stop>=? OR start>=COALESCE((SELECT MAX(stop) FROM served),0))",now,stop,now);
    }
    /** For how long the hall has served since then, without the time left out after a freeze. */
    private long served(long from) throws SQLException {
        try (var p=db.prepareStatement("""
                SELECT COALESCE(SUM(s.stop-MAX(s.start,?)-(SELECT COALESCE(SUM(MAX(0,MIN(s.stop,h.stop)-MAX(s.start,h.start,?))),0) FROM held h)),0)
                FROM served s WHERE s.stop>?""")) {
            p.setLong(1,from); p.setLong(2,from); p.setLong(3,from);
            try (var r=p.executeQuery()) { r.next(); return r.getLong(1); }
        }
    }

    /** Reads the dealers' transactions not read before. False if some are left for the next round. */
    private boolean readSpends(Source source) throws Exception {
        int n=0;
        for (var m:ledger.dealerSpends()) {
            String key=m.network()+"|"+m.tx().txid();
            if (spends.containsKey(key)) continue;
            if (n++==READS) return false;
            byte[] raw=source.tx(m.network(),m.tx().txid());
            require(BlockProof.hash(raw).equals(m.tx().txid()),"Transaction ID and bytes differ");
            var tx=RawTx.parse(raw,m.network()==Network.BCH);
            var s=new Spend(tx.inputs().stream().map(i->i.id()+":"+i.index()).toList(),
                    tx.outputs().stream().map(BchTransfer.Output::units).toList(),tx.outputs().stream().map(BchTransfer.Output::script).toList());
            write("INSERT INTO spends VALUES(?,?,?)",m.network().name(),m.tx().txid(),JSON.toJson(s));
            spends.put(key,s);
        }
        return true;
    }

    /** Whether the services of every dealer and of every hall they name were read. */
    private boolean named() {
        for (Dealer d:config.dealers()) {
            if (!histories.containsKey(d.sid())) return false;
            for (String sid:hallsOf(histories.get(d.sid()))) if (!histories.containsKey(sid)) return false;
        }
        return true;
    }
    private static Set<String> hallsOf(List<ServiceHistory> dealer) {
        Set<String> out=new LinkedHashSet<>();
        for (var r:FeeTerms.owned(dealer)) { String sid=FeeTerms.hall(r); if (sid!=null) out.add(sid); }
        return out;
    }
    private void readServices(Source source,long now) throws Exception {
        Map<String,List<ServiceHistory>> got=new LinkedHashMap<>();
        for (Dealer d:config.dealers()) {
            var h=source.history(d.sid());
            require(FeeTerms.owned(h).get(0).getSigner().equals(d.owner()),"Another owner published the dealer "+d.sid());
            got.put(d.sid(),h);
            for (String sid:hallsOf(h)) if (!got.containsKey(sid)) {
                var hall=source.history(sid);
                FeeTerms.owned(hall);
                got.put(sid,hall);
            }
        }
        synchronized (db) {
            db.setAutoCommit(false);
            try {
                for (var e:got.entrySet()) write("INSERT OR REPLACE INTO services VALUES(?,?,?)",e.getKey(),now,JSON.toJson(e.getValue()));
                db.commit();
            } catch (SQLException | RuntimeException e) { db.rollback(); throw e; }
            finally { db.setAutoCommit(true); }
        }
        histories.clear();
        histories.putAll(got);
        read=now;
    }

    /** A DOGE payment the chain holds under another ID than the one its order is named by. */
    void renamed(String id,String first) throws SQLException {
        write("INSERT OR REPLACE INTO renamed VALUES(?,?)",id,first);
    }
    private String first(String id) throws SQLException {
        synchronized (db) { try (var p=db.prepareStatement("SELECT first FROM renamed WHERE id=?")) {
            p.setString(1,id);
            try (var r=p.executeQuery()) { return r.next()?r.getString(1):null; }
        } }
    }

    // --- the debts

    /** A dealer's own transaction with a reference, as mined. */
    private record Paid(Ledger.Moved at,Spend spend,long fee) {
        String output(int i) { return i<spend.scripts().size()?spend.scripts().get(i):null; }
    }
    private record Credit(long time,long units) {}

    private long height(long time,Tips tips) throws SQLException {
        Long known=heights.get(time);
        if (known!=null) return known;
        long h=ledger.fchHeight(time);
        // Deeper than any reorganization the ledger follows: it can't change any more.
        if (h<tips.fch().height()-Monitor.maxRollback(Network.FCH)) heights.put(time,h);
        return h;
    }
    /** When a block had {@code depth} confirmations, or null if it doesn't yet. */
    private Long deep(Network n,long height,int depth,Tips tips) throws SQLException {
        long at=Math.addExact(height,depth-1L);
        return at>tips.get(n).height()?null:ledger.time(n,at);
    }

    private Snapshot compute(boolean certain,long now) throws SQLException {
        // No round may write between two reads.
        synchronized (ledger) { return read(certain,now); }
    }
    private Snapshot read(boolean certain,long now) throws SQLException {
        Tips tips=ledger.status().tips();
        var moved=ledger.dealerSpends();
        var deposits=ledger.deposits();
        for (var m:moved) certain&=spends.containsKey(m.network()+"|"+m.tx().txid());
        Map<String,List<ServiceHistory>> halls=new HashMap<>();
        histories.forEach((sid,h)->halls.put(sid,FeeTerms.owned(h)));
        Map<String,Account> out=new LinkedHashMap<>();
        for (Dealer d:config.dealers()) out.put(d.sid(),account(d,halls.get(d.sid()),halls,moved,deposits,tips,certain,now));
        return new Snapshot(tips,certain,Collections.unmodifiableMap(out),halls);
    }

    private Account account(Dealer d,List<ServiceHistory> own,Map<String,List<ServiceHistory>> halls,List<Ledger.Moved> moved,
                            List<Event> deposits,Tips tips,boolean certain,long now) throws SQLException {
        // Only what the dealer's own key signed counts, by the reference it carries.
        Map<String,List<Paid>> marked=new HashMap<>();
        for (var m:moved) {
            var s=spends.get(m.network()+"|"+m.tx().txid());
            if (s==null) continue;
            var watches=config.watches(m.network());
            if (m.tx().inputs().size()!=s.coins().size() || !m.tx().inputs().stream().allMatch(l->{
                var w=watches.get(l.address());
                return w.role()==Role.DEALER && w.dealer().sid().equals(d.sid());
            })) continue;
            long fee=0;
            for (Leg l:m.tx().inputs()) fee=Math.addExact(fee,l.amount());
            for (long x:s.amounts()) fee=Math.subtractExact(fee,x);
            for (String script:new LinkedHashSet<>(s.scripts())) if (script.startsWith("6a40"))
                marked.computeIfAbsent(m.network()+"|"+script,k->new ArrayList<>()).add(new Paid(m,s,fee));
        }
        var latest=own.get(own.size()-1);
        boolean follows=FeeTerms.lists(latest,Setup.DEALER_V6_DID);
        Map<Network,Map<String,Debt>> debts=new LinkedHashMap<>();
        Map<Network,Left> left=new LinkedHashMap<>();
        boolean overdue=false;
        for (Network n:config.networks()) {
            Map<String,List<Credit>> credits=new LinkedHashMap<>();
            Map<String,Long> earned=new LinkedHashMap<>(), open=new LinkedHashMap<>();
            Set<String> recent=new HashSet<>();
            long owner=0, openOwner=0;
            earned.put(config.hallId(),0L);
            for (String sid:hallsOf(own)) earned.putIfAbsent(sid,0L);
            for (Event e:deposits) {
                if (!e.sid().equals(d.sid()) || e.network()!=n) continue;
                var r=FeeTerms.at(own,e);
                String hall=r==null?null:FeeTerms.hall(r);
                if (hall==null) continue;
                long mine=share(e.amount(),FeeTerms.rate(r,"swapFee")), theirs=share(e.amount(),FeeTerms.rate(r,"hallFee"));
                var payout=payout(d,e,marked);
                if (payout==null) {
                    if (returned(e,marked)) continue;
                    openOwner=Math.addExact(openOwner,mine);
                    open.merge(hall,theirs,Math::addExact);
                    continue;
                }
                owner=Math.addExact(owner,mine);
                earned.merge(hall,theirs,Math::addExact);
                var there=payout.at();
                Long a=deep(there.network(),there.height(),FeeTerms.limits(r,there.network()).confirmations(),tips);
                Long b=deep(n,e.block().height(),Math.max(Setup.margin(n),FeeTerms.limits(r,n).confirmations()),tips);
                if (a==null || b==null) recent.add(hall);
                else credits.computeIfAbsent(hall,k->new ArrayList<>()).add(new Credit(Math.max(a,b),theirs));
            }
            var limits=FeeTerms.limits(latest,n);
            long ownerPaid=0;
            Map<String,Long> rest=new HashMap<>(), openRest=new HashMap<>(), next=new HashMap<>();
            Map<String,Debt> one=new LinkedHashMap<>();
            for (var e:earned.entrySet()) {
                String hall=e.getKey();
                long paid=0, number=1;
                String last=null;
                for (long i=1,end=100;i<=end;i++) {
                    for (Paid p:marked.getOrDefault(n+"|"+referenceScript(FeeTerms.digest(d.sid(),n,hall,i,"fee")),List.of())) {
                        number=i+1;
                        end=i+100;
                        last=p.at().tx().txid();
                        // A number is used up even if its money went astray: what counts is what the hall received.
                        long at=n==Network.FCH?p.at().height():height(p.at().time(),tips);
                        var scripts=halls.containsKey(hall)?FeeTerms.hallScripts(halls.get(hall),at):Set.<String>of();
                        if (scripts.contains(p.output(0))) paid=Math.addExact(paid,p.spend().amounts().get(0));
                        ownerPaid=Math.addExact(ownerPaid,Math.addExact(p.fee(),ownerPart(d,p,1)));
                    }
                }
                long all=Math.subtractExact(e.getValue(),paid);
                rest.put(hall,all);
                openRest.put(hall,Math.addExact(all,open.getOrDefault(hall,0L)));
                next.put(hall,number);
                var debt=debt(own,halls.get(hall),hall,n,limits,follows,e.getValue(),paid,number,last,
                        credits.getOrDefault(hall,List.of()),recent.contains(hall),certain,now,tips);
                one.put(hall,debt);
                overdue|=hall.equals(config.hallId()) && debt.state().equals("OVERDUE");
            }
            long nextOwner=1;
            for (long i=1,end=100;i<=end;i++)
                for (Paid p:marked.getOrDefault(n+"|"+referenceScript(FeeTerms.digest(d.sid(),n,d.sid(),i,"ownerfee")),List.of())) {
                    nextOwner=i+1;
                    end=i+100;
                    ownerPaid=Math.addExact(ownerPaid,Math.addExact(p.fee(),ownerPart(d,p,0)));
                }
            long mine=Math.subtractExact(owner,ownerPaid);
            debts.put(n,Collections.unmodifiableMap(one));
            left.put(n,new Left(mine,Math.addExact(mine,openOwner),rest,openRest,next,nextOwner));
        }
        return new Account(debts,left,own,overdue);
    }

    static long share(long amount,long bps) {
        return java.math.BigInteger.valueOf(amount).multiply(java.math.BigInteger.valueOf(bps)).divide(java.math.BigInteger.valueOf(10_000)).longValueExact();
    }
    /** What a payment's output {@code i} sent the swap owner: nothing if it is the change or the reference. */
    private static long ownerPart(Dealer d,Paid p,int i) {
        String s=p.output(i);
        return s==null || s.startsWith("6a") || s.equals(Relay.p2pkh(d.fch().dealer()))?0:p.spend().amounts().get(i);
    }
    private Paid payout(Dealer d,Event e,Map<String,List<Paid>> marked) throws SQLException {
        return settled(e,"pay",e.network()==Network.FCH?config.quote():Network.FCH,marked);
    }
    private boolean returned(Event e,Map<String,List<Paid>> marked) throws SQLException {
        return settled(e,"refund",e.network(),marked)!=null || settled(e,"hold",e.network(),marked)!=null;
    }
    private Paid settled(Event e,String action,Network on,Map<String,List<Paid>> marked) throws SQLException {
        var got=marked.get(on+"|"+referenceScript(e.marker(action)));
        if (got==null && e.network()==Network.DOGE) {
            String first=first(e.id());
            if (first!=null) got=marked.get(on+"|"+referenceScript(e.named(first).marker(action)));
        }
        return got==null?null:got.get(0);
    }

    private Debt debt(List<ServiceHistory> own,List<ServiceHistory> hall,String sid,Network n,FeeTerms.Limits limits,boolean follows,
                      long earned,long paid,long next,String last,List<Credit> credits,boolean recent,boolean certain,long now,Tips tips) throws SQLException {
        long payable=-paid;
        for (Credit c:credits) payable=Math.addExact(payable,c.units());
        Long minimum=hall==null || !follows?null:least(own,hall,sid,n,limits,tips.fch().height(),now);
        if (minimum==null) return new Debt(earned,payable,paid,null,"NONE",null,next,last);
        boolean gone=!sid.equals(FeeTerms.hall(own.get(own.size()-1)));
        // After the dealer left, its last swap has to be final before it pays the rest.
        if (gone && recent) return new Debt(earned,payable,paid,minimum,"ACCRUING",null,next,last);
        if (payable<minimum) return new Debt(earned,payable,paid,minimum,gone?"CLOSED":"ACCRUING",null,next,last);
        // Every payment so far went to the oldest fees: due since the rest reached the minimum that counted then.
        TreeMap<Long,Long> at=new TreeMap<>();
        for (Credit c:credits) at.merge(c.time(),c.units(),Math::addExact);
        for (var r:own) at.putIfAbsent(r.getTime(),0L);
        for (var r:hall) {
            Long counts=ledger.time(Network.FCH,Math.addExact(r.getHeight(),FeeTerms.WAIT));
            if (counts!=null) at.putIfAbsent(counts,0L);
        }
        long sum=-paid;
        Long due=null;
        for (var e:at.entrySet()) {
            sum=Math.addExact(sum,e.getValue());
            Long then=e.getKey()<=ledgerStart()?null:least(own,hall,sid,n,limits,height(e.getKey(),tips),e.getKey());
            if (then==null || sum<then) due=null;
            else if (due==null) due=e.getKey();
        }
        if (due==null) due=now; // The minimum fell between two blocks we know: count from here.
        boolean late=certain && served(due)>=GRACE;
        return new Debt(earned,payable,paid,minimum,late?"OVERDUE":"DUE",due,next,last);
    }
    /** Block times before the first observed block are unknown, and the hall served nobody then. */
    private long ledgerStart() throws SQLException {
        Long first=ledger.time(Network.FCH,config.start().fch().height()+1);
        return first==null?Long.MAX_VALUE:first-1;
    }
    /** The minimum that counts at a time, or null if nothing is collected then. */
    private static Long least(List<ServiceHistory> own,List<ServiceHistory> hall,String sid,Network n,FeeTerms.Limits limits,long fch,long time) {
        Long published=FeeTerms.minimum(hall,n,fch);
        ServiceHistory r=null;
        for (var x:own) if (x.getTime()<=time) r=x;
        if (published==null || r==null || !FeeTerms.lists(r,Setup.DEALER_V6_DID)) return null;
        // A hall the dealer has left gets the rest without waiting for its minimum.
        return sid.equals(FeeTerms.hall(r))?Math.max(published,limits.floor(n)):Math.max(limits.minOutput(),limits.floor(n));
    }

    // --- the call

    /** {@code swap_hall.fees}: the dealer's debts to this hall. Null for an unknown dealer. */
    Map<String,Object> fees(String sid) {
        var s=snapshot;
        if (config.dealers().stream().noneMatch(d->d.sid().equals(sid))) return null;
        if (s==null) throw new IllegalStateException("Fees not computed yet");
        Map<String,Object> assets=new LinkedHashMap<>();
        s.dealers().get(sid).debts().forEach((n,d)->assets.put(n.name(),d.get(config.hallId())));
        Map<String,Object> out=new LinkedHashMap<>();
        out.put("dealerSid",sid);
        out.put("assets",assets);
        out.put("complete",s.certain());
        out.put("scannedTo",s.tips());
        return out;
    }

    /** The earlier transaction of the dealer that spent this coin, or null. */
    String spender(Network n,String coin) {
        for (var e:spends.entrySet())
            if (e.getKey().startsWith(n+"|") && e.getValue().coins().contains(coin)) return e.getKey().substring(n.name().length()+1);
        return null;
    }
    Config config() { return config; }
    Ledger ledger() { return ledger; }
    Source source() { return source.get(); }

    private void write(String sql,Object... args) throws SQLException {
        synchronized (db) { try (var p=db.prepareStatement(sql)) {
            for (int i=0;i<args.length;i++) p.setObject(i+1,args[i]);
            p.executeUpdate();
        } }
    }
    @Override public void close() throws SQLException { synchronized (db) { db.close(); } }
}
