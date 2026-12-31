package org.freecash.swaphall;

import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import static org.freecash.swaphall.Model.*;

/** Small local operational journal, separate from the atomic two-network observation ledger. */
final class MonitorStore implements AutoCloseable {
    private final Connection db;
    record Totals(long rounds,long failures,long conflicts,long disagreements,long lastSuccess,
                  int consecutiveFailures,long retryAfter,boolean frozen,
                  /* Rounds in a row with a hash conflict left unsettled. Absent, so 0, in older journals. */
                  int conflictRounds) {
        Totals(long rounds,long failures,long conflicts,long disagreements,long lastSuccess,
               int consecutiveFailures,long retryAfter,boolean frozen) {
            this(rounds,failures,conflicts,disagreements,lastSuccess,consecutiveFailures,retryAfter,frozen,0);
        }
    }
    /** {@code today}: requests on the last UTC day with a round. */
    record Usage(long samples,long requests,long elapsedMs,long failures,long reportedCharge,long today) {}

    MonitorStore(Path file,String binding) throws SQLException {
        db=DriverManager.getConnection("jdbc:sqlite:"+file.toAbsolutePath());
        try (Statement s=db.createStatement()) {
            s.execute("PRAGMA journal_mode=WAL");
            s.execute("PRAGMA synchronous=FULL");
            s.execute("CREATE TABLE IF NOT EXISTS stats(id INTEGER PRIMARY KEY CHECK(id=1),binding TEXT,body TEXT)");
            s.execute("CREATE TABLE IF NOT EXISTS usage(provider TEXT PRIMARY KEY,samples INTEGER,requests INTEGER,ms INTEGER,failures INTEGER,charge INTEGER)");
            s.execute("CREATE TABLE IF NOT EXISTS daily(day INTEGER,provider TEXT,requests INTEGER,PRIMARY KEY(day,provider))");
            s.execute("CREATE TABLE IF NOT EXISTS samples(n INTEGER PRIMARY KEY,body TEXT)");
            try (var p=db.prepareStatement("INSERT OR IGNORE INTO stats VALUES(1,?,?)")) {
                p.setString(1,binding);
                p.setString(2,JSON.toJson(new Totals(0,0,0,0,0,0,0,false)));
                p.executeUpdate();
            }
            try (var rs=s.executeQuery("SELECT binding FROM stats WHERE id=1")) {
                require(rs.next() && binding.equals(rs.getString(1)),"Different monitor configuration");
            }
        } catch (RuntimeException | SQLException e) { db.close(); throw e; }
    }
    Totals totals() throws SQLException {
        try (var s=db.createStatement(); var r=s.executeQuery("SELECT body FROM stats WHERE id=1")) {
            if (!r.next()) throw new SQLException("Missing monitor state");
            return JSON.fromJson(r.getString(1),Totals.class);
        }
    }
    Map<String,Usage> usage() throws SQLException {
        Map<String,Usage> out=new TreeMap<>();
        try (var s=db.createStatement(); var r=s.executeQuery("""
                SELECT u.*,COALESCE(d.requests,0) FROM usage u LEFT JOIN daily d
                ON d.provider=u.provider AND d.day=(SELECT MAX(day) FROM daily)
                """)) {
            while (r.next()) out.put(r.getString(1),new Usage(r.getLong(2),r.getLong(3),r.getLong(4),r.getLong(5),r.getLong(6),r.getLong(7)));
        }
        return out;
    }
    com.google.gson.JsonObject last() throws SQLException {
        try (var s=db.createStatement(); var r=s.executeQuery("SELECT body FROM samples ORDER BY n DESC LIMIT 1")) {
            return r.next()?JSON.fromJson(r.getString(1),com.google.gson.JsonObject.class):null;
        }
    }
    void save(Totals counts,Monitor.Round round) throws SQLException {
        db.setAutoCommit(false);
        try (var sample=db.prepareStatement("INSERT INTO samples VALUES(?,?)");
             var stats=db.prepareStatement("UPDATE stats SET body=? WHERE id=1");
             var update=db.prepareStatement("""
               INSERT INTO usage VALUES(?,1,?,?,?,?) ON CONFLICT(provider) DO UPDATE SET
               samples=samples+1,requests=requests+excluded.requests,ms=ms+excluded.ms,
               failures=failures+excluded.failures,charge=charge+excluded.charge
               """);
             var daily=db.prepareStatement("""
               INSERT INTO daily VALUES(?,?,?) ON CONFLICT(day,provider) DO UPDATE SET requests=requests+excluded.requests
               """);
             var old=db.prepareStatement("DELETE FROM daily WHERE day<?");
             var trim=db.prepareStatement("DELETE FROM samples WHERE n<=?")) {
            sample.setLong(1,counts.rounds());
            sample.setString(2,JSON.toJson(round));
            sample.executeUpdate();
            stats.setString(1,JSON.toJson(counts));
            stats.executeUpdate();
            for (var trace:round.traces()) for (var p:trace.samples) {
                update.setString(1,p.name());
                update.setInt(2,p.requests());
                update.setLong(3,p.elapsedMs());
                update.setInt(4,p.failures());
                update.setLong(5,p.reportedCharge()==null?0:p.reportedCharge());
                update.executeUpdate();
                daily.setLong(1,round.finishedAt()/86_400);
                daily.setString(2,p.name());
                daily.setInt(3,p.requests());
                daily.executeUpdate();
            }
            old.setLong(1,round.finishedAt()/86_400-60);
            old.executeUpdate();
            trim.setLong(1,counts.rounds()-2048);
            trim.executeUpdate();
            db.commit();
        } catch (SQLException | RuntimeException e) {
            db.rollback();
            throw e;
        } finally { db.setAutoCommit(true); }
    }
    public void close() throws SQLException { db.close(); }
}
