package org.freecash.swaphall;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.time.*;
import java.util.*;

import static org.freecash.swaphall.Model.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * PLAN "Verification before real funds" item 2: the same valid payment gives the same result for a
 * wallet with no hint, a correct hint, a duplicate hint and a forged hint. Two halls scan the same
 * chain data. One receives every kind of hint before, between and after its scans. Every public and
 * dealer response must be byte-identical.
 */
class HintInvarianceTest {
    @TempDir Path dir;
    private final HttpClient client = HttpClient.newHttpClient();
    private final String token = digest("hint invariance token");

    private HttpResponse<String> send(int port, String path, String auth, String post) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(4));
        if (auth != null) req.header("Authorization", "Bearer " + auth);
        if (post != null) req.POST(HttpRequest.BodyPublishers.ofString(post));
        return client.send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void hint(int port, String network, String txid) throws Exception {
        var r = send(port, "/payments/notify", null, JSON.toJson(Map.of("network", network, "txid", txid)));
        assertEquals(202, r.statusCode(), r.body());
    }

    /**
     * Each hall process has its own random session in snapshotId, and checkedAt is its scan time.
     * Neither depends on hints. Tips, orders, fees and history are compared byte for byte.
     */
    private static String stable(String body) {
        return body.replaceAll("\"snapshotId\":\"[0-9a-f]{64}\"", "\"snapshotId\":\"*\"")
                .replaceAll("\"checkedAt\":[0-9]+", "\"checkedAt\":0");
    }

    /** Every read a wallet or the dealer can make, keyed by path. */
    private Map<String,String> views(int port, String sid, List<String> payments) throws Exception {
        Map<String,String> out = new LinkedHashMap<>();
        List<String> paths = new ArrayList<>(List.of("/health", "/dealers", "/dealers/" + sid + "/history?after=0&limit=100"));
        for (String p : payments) paths.add("/payments/" + p);
        paths.add("/payments/FCH/" + digest("forged payment"));
        for (String path : paths) {
            var r = send(port, path, null, null);
            out.put(path, r.statusCode() + " " + stable(r.body()));
        }
        var feed = send(port, "/dealer/orders?after=0&limit=50", token, null);
        out.put("/dealer/orders", feed.statusCode() + " " + stable(feed.body()));
        return out;
    }

    @Test void hintsNeverChangeOrdersFeesOrPublicHistory() throws Exception {
        Config c = LedgerTest.config();
        String sid = c.dealers().get(0).sid();
        Clock fixed = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC);
        try (Ledger plain = new Ledger(dir.resolve("plain"), c);
             Ledger hinted = new Ledger(dir.resolve("hinted"), c);
             HallHttp a = new HallHttp(plain, 0, Map.of(sid, token), fixed);
             HallHttp b = new HallHttp(hinted, 0, Map.of(sid, token), fixed)) {
            a.start();
            b.start();
            // Forged hints before any scan: unknown IDs, the wrong network, an unrelated ID.
            hint(b.port(), "FCH", digest("forged payment"));
            hint(b.port(), "BCH", digest("forged payment"));
            hint(b.port(), "BCH", digest("unrelated"));
            LedgerTest.scan(plain);
            LedgerTest.scan(hinted);

            List<String> payments = new ArrayList<>();
            for (Entry e : plain.page(sid, 0, 50, false).entries())
                payments.add(e.event().network() + "/" + e.event().txid());
            assertFalse(payments.isEmpty());
            // Correct hints, each repeated, then the same IDs on the other network.
            for (String p : payments) {
                String[] part = p.split("/");
                hint(b.port(), part[0], part[1]);
                hint(b.port(), part[0], part[1]);
                hint(b.port(), part[0].equals("FCH") ? "BCH" : "FCH", part[1]);
            }
            LedgerTest.scan(plain);
            LedgerTest.scan(hinted);

            Map<String,String> expected = views(a.port(), sid, payments), actual = views(b.port(), sid, payments);
            assertEquals(expected.keySet(), actual.keySet());
            for (String path : expected.keySet())
                assertEquals(expected.get(path), actual.get(path), path);
            // A forged ID stays absent, which means unknown in this scan, never a credit.
            String forged = expected.get("/payments/FCH/" + digest("forged payment"));
            assertTrue(forged.startsWith("200 ") && forged.contains("\"credits\":[]"), forged);
            assertTrue(expected.get("/dealer/orders").startsWith("200"));
        }
    }
}
