package org.freecash.swaphall;

import java.nio.file.Path;
import java.sql.*;
import java.time.Instant;
import java.util.*;

import static org.freecash.swaphall.Model.*;

/** One writer, one database per hall. Both chain cutoffs, movements and feed positions commit together. */
public final class Ledger implements AutoCloseable {
    private final Connection db;
    private final Config config;
    private final boolean replay;
    private final String session = UUID.randomUUID().toString();

    // Pin a single SQLite read transaction. Never initialize, migrate or refresh the scan.
    static Ledger replay(Path path, Config config) throws SQLException {
        require(java.nio.file.Files.isRegularFile(path),"Missing observation database");
        return new Ledger(config,DriverManager.getConnection(
                "jdbc:sqlite:" + path.toAbsolutePath().toUri().toASCIIString() + "?mode=ro"));
    }

    private Ledger(Config config, Connection readOnly) throws SQLException {
        this.config = config;
        this.db = readOnly;
        this.replay = true;
        try (Statement s = db.createStatement()) {
            s.execute("PRAGMA query_only=ON");
            db.setAutoCommit(false);
            require(binding(config,true).equals(get("binding")), "Observation configuration mismatch");
            require(status().coverage() == Coverage.COMPLETE, "Incomplete observation");
        } catch (SQLException | RuntimeException e) {
            db.close();
            throw e;
        }
    }

    private static String binding(Config config, boolean observation) {
        return digest((observation ? "swaphall-observation-v1|" : "swaphall-v1|") + JSON.toJson(config));
    }

    boolean isReplay() { return replay; }

    // A new process or a new pair of cutoffs invalidates open client reads.
    String snapshotId(Status status) { return digest(session + "|" + JSON.toJson(status.tips())); }

    public Ledger(Path path, Config config) throws SQLException {
        this(path,config,false);
    }

    Ledger(Path path, Config config, boolean observation) throws SQLException {
        this.config = config;
        this.replay = false;
        db = DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath());
        try (Statement s = db.createStatement()) {
            s.execute("PRAGMA busy_timeout=5000");
            s.execute("PRAGMA journal_mode=WAL");
            s.execute("PRAGMA synchronous=FULL");
            s.execute("PRAGMA foreign_keys=ON");
            db.setAutoCommit(false);
            s.execute("CREATE TABLE IF NOT EXISTS meta(k TEXT PRIMARY KEY,v TEXT NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS balances(net TEXT,address TEXT,units INTEGER NOT NULL CHECK(units>=0),PRIMARY KEY(net,address))");
            s.execute("CREATE TABLE IF NOT EXISTS blocks(net TEXT,height INTEGER,hash TEXT,time INTEGER,PRIMARY KEY(net,height),UNIQUE(net,hash))");
            s.execute("CREATE TABLE IF NOT EXISTS movements(net TEXT,txid TEXT,height INTEGER,body TEXT NOT NULL,PRIMARY KEY(net,txid))");
            s.execute("CREATE TABLE IF NOT EXISTS rounds(n INTEGER PRIMARY KEY,body TEXT NOT NULL)");
            s.execute("""
                CREATE TABLE IF NOT EXISTS events(
                  id TEXT PRIMARY KEY,sid TEXT,net TEXT,txid TEXT,eligible INTEGER,body TEXT NOT NULL,
                  seq INTEGER UNIQUE,round INTEGER REFERENCES rounds(n),time INTEGER)
                """);
            s.execute("CREATE TABLE IF NOT EXISTS rollbacks(n INTEGER PRIMARY KEY,net TEXT,time INTEGER,body TEXT NOT NULL)");
            s.execute("CREATE INDEX IF NOT EXISTS payment ON events(net,txid)");
            s.execute("CREATE INDEX IF NOT EXISTS feed ON events(sid,seq)");
            s.execute("CREATE INDEX IF NOT EXISTS waiting ON events(net,eligible) WHERE seq IS NULL");
            String binding = binding(config,observation);
            if (get("binding") == null) {
                put("binding",binding);
                put("tips",JSON.toJson(config.start()));
                put("checked","0");
                for (Network n : config.networks()) {
                    Head origin = config.start().get(n);
                    write("INSERT INTO blocks VALUES(?,?,?,?)", n,origin.height(),origin.hash(),0);
                    for (var w : config.watches(n).entrySet()) {
                        Watch owner = w.getValue();
                        write("INSERT INTO balances VALUES(?,?,?)",n,w.getKey(),owner.opening());
                    }
                }
            }
            require(binding.equals(get("binding")), "Database belongs to a different configuration");
            if (!Coverage.FORK.name().equals(get("coverage"))) put("coverage",Coverage.STARTING.name());
            db.commit();
            db.setAutoCommit(true);
        } catch (SQLException | RuntimeException e) {
            db.close();
            throw e;
        }
    }

    public Config config() { return config; }
    public synchronized Status status() throws SQLException {
        return new Status(Coverage.valueOf(get("coverage")),JSON.fromJson(get("tips"),Tips.class),
                Long.parseLong(get("checked")),false);
    }
    synchronized void fail(boolean fork) throws SQLException {
        if (!Coverage.FORK.name().equals(get("coverage")))
            put("coverage",fork ? Coverage.FORK.name() : Coverage.INCOMPLETE.name());
    }

    synchronized void commit(Tips previous, Window fch, Window other) throws SQLException {
        db.setAutoCommit(false);
        try {
            Status before = status();
            require(before.coverage() != Coverage.FORK && previous.equals(before.tips()), "Stale scan");
            fch.verify(previous.fch());
            Network quote = config.quote();
            other.verify(previous.get(quote));
            Tips tips = Tips.of(fch.tip(),quote,other.tip());
            if (!tips.equals(previous)) {
                long round = next("SELECT COALESCE(MAX(n),0) FROM rounds");
                write("INSERT INTO rounds VALUES(?,?)",round,JSON.toJson(new Round(round,previous,tips)));
                apply(Network.FCH,fch);
                apply(quote,other);
                sequence(round,tips);
                // Check that even the combined public reserve fits in our integer range.
                listings();
                put("tips",JSON.toJson(tips));
            }
            put("coverage",Coverage.COMPLETE.name());
            put("checked",Long.toString(Instant.now().getEpochSecond()));
            db.commit();
        } catch (SQLException | RuntimeException e) {
            db.rollback();
            throw e;
        } finally {
            db.setAutoCommit(true);
        }
    }

    /** What a rollback removed: the replaced blocks, oldest first, and the shared block below them. */
    record Rollback(Network network, Head to, List<Head> removed) {}

    /**
     * Follows a short reorganization. {@code now} holds the consecutive blocks both sources now report,
     * ending at the checkpoint's height. Returns null if the checkpoint still stands. Otherwise the
     * replaced blocks above the last shared one are dropped, and the next scan reads their replacements.
     * Throws {@link Fork}, changing nothing, when no block given is shared, or when a dropped block holds
     * a movement of a watched address or was the cutoff of a round that published an event: balances,
     * payments and their order are never rewritten, so those cases stay with the operator.
     */
    synchronized Rollback rollback(Network n, List<Head> now) throws SQLException {
        Status before = status();
        require(before.coverage() != Coverage.FORK, "Ledger frozen");
        Head tip = before.tips().get(n);
        require(!now.isEmpty() && now.get(now.size()-1).height() == tip.height(), "Wrong rollback range");
        for (int i=1; i<now.size(); i++)
            require(now.get(i).height() == now.get(i-1).height()+1, "Rollback range has a gap");
        if (now.get(now.size()-1).equals(tip)) return null;
        Head to = null;
        List<Head> removed = new ArrayList<>();
        for (int i=now.size()-1; i>=0 && to==null; i--) {
            Head seen = now.get(i);
            String ours = one("SELECT hash FROM blocks WHERE net=? AND height=?",n,seen.height());
            if (ours == null) throw new Fork();
            if (ours.equals(seen.hash())) to = seen;
            else removed.add(0,new Head(seen.height(),ours));
        }
        if (to == null) throw new Fork();
        String cutoff = "$.current." + n.key() + ".height";
        if (!"0".equals(one("SELECT count(*) FROM movements WHERE net=? AND height>?",n,to.height()))
                || !"0".equals(one("SELECT count(*) FROM events e JOIN rounds r ON e.round=r.n "
                        + "WHERE json_extract(r.body,?)>?",cutoff,to.height())))
            throw new Fork();
        Rollback done = new Rollback(n,to,List.copyOf(removed));
        db.setAutoCommit(false);
        try {
            write("INSERT INTO rollbacks(net,time,body) VALUES(?,?,?)",n,Instant.now().getEpochSecond(),JSON.toJson(done));
            for (Head h : removed) write("DELETE FROM blocks WHERE net=? AND height=? AND hash=?",n,h.height(),h.hash());
            put("tips",JSON.toJson(before.tips().with(n,to)));
            put("coverage",Coverage.INCOMPLETE.name());
            db.commit();
        } catch (SQLException | RuntimeException e) {
            db.rollback();
            throw e;
        } finally {
            db.setAutoCommit(true);
        }
        return done;
    }

    private void apply(Network n, Window window) throws SQLException {
        Map<String,Watch> watches = config.watches(n);
        for (Frame frame : window.frames()) {
            Head block = frame.block();
            write("INSERT INTO blocks VALUES(?,?,?,?)",n,block.height(),block.hash(),frame.time());
            for (Movement tx : frame.transactions()) {
                write("INSERT INTO movements VALUES(?,?,?,?)",n,tx.txid(),block.height(),JSON.toJson(tx));
                Set<String> senders = new HashSet<>();
                for (Leg leg : tx.inputs()) {
                    senders.add(watch(watches,leg).dealer().sid());
                    adjust(n,leg.address(),-leg.amount());
                }
                for (Leg leg : tx.outputs()) {
                    Watch w = watch(watches,leg);
                    Dealer d = w.dealer();
                    String sid = d.sid();
                    Side side = d.side(n);
                    adjust(n,leg.address(),leg.amount());
                    Kind kind;
                    // A change output or transfer between controlled addresses cannot create a swap.
                    if (tx.position() == 0) kind = Kind.REVIEW; // A block reward has no payer.
                    else if (!senders.isEmpty())
                        kind = senders.equals(Set.of(sid)) ? Kind.INTERNAL : Kind.REVIEW;
                    // A payment to an earlier dealer address after its sweep: the new key never settles it.
                    else if (w.afterSweep(block.height())) kind = Kind.REVIEW;
                    else if (w.role() == Role.VAULT) kind = Kind.DONATION;
                    // Up to the published start, money reaching the dealer is its owner's funding, never a swap.
                    else if (w.role() == Role.DEALER && side.beforeStart(block.height())) kind = Kind.DONATION;
                    else if (w.role() == Role.RECOVERY || tx.outputs().size() != 1) kind = Kind.REVIEW;
                    else kind = Kind.PAYMENT;
                    String id = sid + "|" + n + "|" + tx.txid() + "|" + leg.index();
                    long eligible = Math.addExact(block.height(),side.confirmations()-1L);
                    Event event = new Event(id,sid,n,tx.txid(),leg.index(),leg.amount(),block,frame.time(),
                            tx.position(),eligible,kind,d.revision(),side.refundFee(n));
                    write("INSERT INTO events(id,sid,net,txid,eligible,body) VALUES(?,?,?,?,?,?)",
                            id,sid,n,tx.txid(),eligible,JSON.toJson(event));
                }
            }
        }
    }

    private Watch watch(Map<String,Watch> watches, Leg leg) {
        Watch result = watches.get(leg.address());
        require(result != null, "Unexpected watch address");
        return result;
    }
    private void adjust(Network network, String address, long delta) throws SQLException {
        long next = Math.addExact(units(network,address),delta);
        require(next >= 0, "Incomplete balance history");
        write("UPDATE balances SET units=? WHERE net=? AND address=?",next,network,address);
    }

    private record Candidate(Event event,long time) {}
    private Deque<Candidate> ready(Network network, Head tip) throws SQLException {
        List<Candidate> candidates = new ArrayList<>();
        try (PreparedStatement ps = statement("""
                SELECT e.body,b.time FROM events e LEFT JOIN blocks b ON e.net=b.net AND e.eligible=b.height
                WHERE e.net=? AND e.seq IS NULL AND e.eligible<=?
                """,network,tip.height()); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long time = rs.getLong(2);
                require(!rs.wasNull() && time > 0, "Missing eligibility block");
                candidates.add(new Candidate(JSON.fromJson(rs.getString(1),Event.class),time));
            }
        }
        candidates.sort(Comparator.comparingLong((Candidate c) -> c.event.eligibleHeight())
                .thenComparingLong(c -> c.event.block().height()).thenComparingInt(c -> c.event.position())
                .thenComparingInt(c -> c.event.output()));
        return new ArrayDeque<>(candidates);
    }

    // Compare only the two heads. A backwards timestamp never reorders one chain.
    private void sequence(long round, Tips tips) throws SQLException {
        Deque<Candidate> left = ready(Network.FCH,tips.fch());
        Deque<Candidate> right = ready(config.quote(),tips.get(config.quote()));
        long seq = next("SELECT COALESCE(MAX(seq),0) FROM events");
        while (!left.isEmpty() || !right.isEmpty()) {
            Candidate item = right.isEmpty() || !left.isEmpty() && left.peek().time <= right.peek().time
                    ? left.remove() : right.remove();
            write("UPDATE events SET seq=?,round=?,time=? WHERE id=? AND seq IS NULL",
                    seq,round,item.time,item.event.id());
            seq = Math.incrementExact(seq);
        }
    }

    public synchronized List<Listing> listings() throws SQLException {
        List<Listing> result = new ArrayList<>();
        for (Dealer d : config.dealers()) {
            Balance other = balance(d,config.quote());
            boolean bch = config.quote() == Network.BCH;
            result.add(new Listing(d,balance(d,Network.FCH),bch ? other : null,false,bch ? null : other));
        }
        return result;
    }
    private Balance balance(Dealer d, Network n) throws SQLException {
        Side s = d.side(n);
        long dealer = units(n,s.dealer()), vault = units(n,s.vault());
        return new Balance(dealer,vault,units(n,s.recovery()),Math.addExact(dealer,vault));
    }

    public synchronized List<Payment> payments(Network n, String txid) throws SQLException {
        require(hex(txid) && config.networks().contains(n), "Invalid transaction ID or chain");
        List<Payment> out = new ArrayList<>();
        try (PreparedStatement ps = statement("SELECT body,seq,round FROM events WHERE net=? AND txid=? ORDER BY id",n,txid);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Event e = JSON.fromJson(rs.getString(1),Event.class);
                long seq = rs.getLong(2);
                boolean order = e.kind() == Kind.PAYMENT;
                String status = seq == 0 ? "CONFIRMING" : order ? "OBSERVED" : e.kind().name();
                out.add(new Payment(e,status,seq,rs.getLong(3),order ? e.marker("pay") : null,
                        order ? e.marker("hold") : null,order ? e.marker("refund") : null));
            }
        }
        return out;
    }

    private static String filter(boolean ordersOnly) {
        return "FROM events WHERE sid=? AND seq IS NOT NULL "
                + (ordersOnly ? "AND json_extract(body,'$.kind')='PAYMENT' " : "");
    }

    synchronized long count(String sid, boolean ordersOnly) throws SQLException {
        return Long.parseLong(one("SELECT count(*) " + filter(ordersOnly),sid));
    }

    public synchronized Page page(String sid, long after, int limit, boolean ordersOnly) throws SQLException {
        config.dealer(sid);
        require(after >= 0 && limit >= 1 && limit <= 100, "Invalid page");
        Status status = status();
        if (ordersOnly && status.coverage() != Coverage.COMPLETE)
            throw new IllegalStateException("Scan coverage incomplete");
        List<Entry> entries = new ArrayList<>();
        Set<Long> rounds = new LinkedHashSet<>();
        boolean more = false;
        String sql = "SELECT seq,round,time,body " + filter(ordersOnly) + "AND seq>? ORDER BY seq LIMIT ?";
        try (PreparedStatement ps = statement(sql,sid,after,limit+1); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                if (entries.size() == limit) { more = true; break; }
                after = rs.getLong(1);
                rounds.add(rs.getLong(2));
                entries.add(new Entry(after,rs.getLong(2),rs.getLong(3),JSON.fromJson(rs.getString(4),Event.class)));
            }
        }
        List<Round> cutoffs = new ArrayList<>();
        for (long n : rounds) cutoffs.add(JSON.fromJson(one("SELECT body FROM rounds WHERE n=?",n),Round.class));
        return new Page(status,entries,cutoffs,after,more);
    }

    /** The observed order with this ID for a dealer, or null. */
    public synchronized Event order(String sid, String id) throws SQLException {
        long after=0;
        while (true) {
            Page page=page(sid,after,100,true);
            for (Entry e:page.entries()) if (e.event().id().equals(id)) return e.event();
            if (!page.hasMore()) return null;
            after=page.nextAfter();
        }
    }

    /**
     * The observed order {@code id} names, when the chain now holds that payment under another ID (DOGE).
     * {@code deposit} is the payment as it was first mined: its hash must be the ID in {@code id}, and it must
     * spend the same coins and pay the same outputs as the one observed. Returns null if none matches.
     */
    public synchronized Event renamedOrder(String sid, String id, byte[] deposit) throws SQLException {
        String[] p = id.split("\\|",-1);
        require(p.length == 4 && p[0].equals(sid) && p[1].equals(Network.DOGE.name()) && config.quote() == Network.DOGE
                && hex(p[2]) && p[3].matches("0|[1-9][0-9]{0,8}"), "Only a DOGE payment can have another ID");
        require(BlockProof.hash(deposit).equals(p[2]), "The deposit's bytes are not the order's transaction");
        String mined = one("SELECT txid FROM movements WHERE net=? AND json_extract(body,'$.print')=?",
                Network.DOGE,RawTx.print(deposit));
        Event e = mined == null ? null : order(sid,sid + "|" + Network.DOGE + "|" + mined + "|" + p[3]);
        return e == null ? null : e.named(p[2]);
    }

    /** A transaction of a watched address, with its block. */
    record Moved(Network network, long height, long time, Movement tx) {}

    /** Every transaction that spent a coin of a dealer address, oldest first on each chain. */
    synchronized List<Moved> dealerSpends() throws SQLException {
        List<Moved> out = new ArrayList<>();
        for (Network n : config.networks()) {
            var watches = config.watches(n);
            try (PreparedStatement ps = statement("""
                    SELECT m.height,b.time,m.body FROM movements m JOIN blocks b ON b.net=m.net AND b.height=m.height
                    WHERE m.net=? AND json_array_length(m.body,'$.inputs')>0 ORDER BY m.height,json_extract(m.body,'$.position')
                    """,n); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Movement tx = JSON.fromJson(rs.getString(3),Movement.class);
                    if (tx.inputs().stream().anyMatch(l -> watches.get(l.address()).role() == Role.DEALER))
                        out.add(new Moved(n,rs.getLong(1),rs.getLong(2),tx));
                }
            }
        }
        return out;
    }

    /** Every customer payment to a dealer, whatever became of it. */
    synchronized List<Event> deposits() throws SQLException {
        List<Event> out = new ArrayList<>();
        try (PreparedStatement ps = statement("SELECT body FROM events WHERE json_extract(body,'$.kind')='PAYMENT' ORDER BY id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.add(JSON.fromJson(rs.getString(1),Event.class));
        }
        return out;
    }

    /** A block's time, or null outside the observed range. */
    synchronized Long time(Network n, long height) throws SQLException {
        String t = one("SELECT time FROM blocks WHERE net=? AND height=? AND time>0",n,height);
        return t == null ? null : Long.valueOf(t);
    }

    /** The highest FCH block not younger than {@code time}; the first observed one if all are. */
    synchronized long fchHeight(long time) throws SQLException {
        return Long.parseLong(one("SELECT height FROM blocks WHERE net='FCH' AND time<=? ORDER BY height DESC LIMIT 1",time));
    }

    /** What names a mined DOGE transaction whatever its ID, or null. */
    synchronized String print(String txid) throws SQLException {
        return one("SELECT json_extract(body,'$.print') FROM movements WHERE net='DOGE' AND txid=?",txid);
    }

    /** What a mined output pays a watched address, or null. */
    synchronized Leg credit(Network n, String txid, int index) throws SQLException {
        String body = one("SELECT body FROM movements WHERE net=? AND txid=?",n,txid);
        return body == null ? null : JSON.fromJson(body,Movement.class).outputs().stream()
                .filter(l -> l.index() == index).findFirst().orElse(null);
    }

    private long units(Network n, String address) throws SQLException {
        return Long.parseLong(one("SELECT units FROM balances WHERE net=? AND address=?",n,address));
    }
    private long next(String sql) throws SQLException { return Math.incrementExact(Long.parseLong(one(sql))); }
    private String get(String key) throws SQLException { return one("SELECT v FROM meta WHERE k=?",key); }
    private void put(String key,String value) throws SQLException {
        write("INSERT OR REPLACE INTO meta VALUES(?,?)",key,value);
    }
    private String one(String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = statement(sql,args); ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getString(1) : null;
        }
    }
    private void write(String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = statement(sql,args)) {
            if (ps.executeUpdate() != 1) throw new SQLException("Expected a single update");
        }
    }
    private PreparedStatement statement(String sql, Object... args) throws SQLException {
        PreparedStatement ps = db.prepareStatement(sql);
        for (int i=0; i<args.length; i++)
            ps.setObject(i+1,args[i] instanceof Enum<?> e ? e.name() : args[i]);
        return ps;
    }
    @Override public synchronized void close() throws SQLException { db.close(); }
}
