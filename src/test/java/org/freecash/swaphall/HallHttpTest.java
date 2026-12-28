package org.freecash.swaphall;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.net.Socket;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.time.*;
import java.util.*;

import static org.freecash.swaphall.Model.*;
import static org.junit.jupiter.api.Assertions.*;

class HallHttpTest {
    @TempDir Path dir;
    private final HttpClient client = HttpClient.newHttpClient();
    private String base;
    private final String token = digest("only used in tests");

    private HttpResponse<String> request(String path, String auth, String post) throws Exception {
        var req = HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofSeconds(4));
        if (auth != null) req.header("Authorization","Bearer "+auth);
        if (post != null) req.POST(HttpRequest.BodyPublishers.ofString(post));
        return client.send(req.build(),HttpResponse.BodyHandlers.ofString());
    }

    @Test void loopbackFeedResumesAndStopsOnIncompleteCoverage() throws Exception {
        Config c = LedgerTest.config();
        String sid = c.dealers().get(0).sid();
        try (Ledger db = new Ledger(dir.resolve("db"),c);
             HallHttp http = new HallHttp(db,0,Map.of(sid,token))) {
            base="http://127.0.0.1:"+http.port();
            http.start();
            String feed = "/dealer/orders?after=0&limit=1";
            assertEquals(401,request(feed,null,null).statusCode());
            assertEquals(401,request(feed,"wrong",null).statusCode());
            assertEquals(503,request(feed,token,null).statusCode());
            LedgerTest.scan(db);
            assertEquals(200,request("/health",null,null).statusCode());
            var listings = request("/dealers",null,null);
            assertFalse(listings.body().contains(token));
            assertTrue(listings.body().contains("\"available\":false"));
            var page = JSON.fromJson(request(feed,token,null).body(),Page.class);
            assertEquals(1,page.nextAfter());
            assertTrue(page.hasMore());
            assertEquals(Network.BCH,page.entries().get(0).event().network());
            var next = JSON.fromJson(request("/dealer/orders?after=1",token,null).body(),Page.class);
            assertEquals(1,next.entries().size());
            assertEquals(Network.FCH,next.entries().get(0).event().network());
            String txid = next.entries().get(0).event().txid();
            var credit = request("/payments/FCH/"+txid,null,null);
            assertEquals(200,credit.statusCode());
            assertTrue(credit.body().contains("OBSERVED"));
            assertFalse(credit.body().contains("PAID"));
            String path = "/dealers/"+sid+"/history";
            assertTrue(request(path,null,null).body().contains("DONATION"));
            assertEquals(400,request(path+"?limit=101",null,null).statusCode());
            assertEquals(400,request(feed+"&after=1",token,null).statusCode());
            assertEquals(501,request("/dealer/deliveries",token,"{}").statusCode());
            db.fail(false);
            assertEquals(503,request(feed,token,null).statusCode());
            assertTrue(request(path,null,null).body().contains("INCOMPLETE"));
        }
    }

    @Test void immutableReplayIdentifiesTheEntireResultEvenOnAnEmptyPage() throws Exception {
        Config c = LedgerTest.config();
        String sid = c.dealers().get(0).sid();
        Path path = dir.resolve("recorded scan.db");
        Status original;
        try (Ledger db = new Ledger(path,c,true)) {
            assertThrows(IllegalArgumentException.class, () -> Ledger.replay(path,c));
            original = LedgerTest.scan(db);
        }
        try (Ledger db = Ledger.replay(path,c);
             HallHttp http = new HallHttp(db,0,Map.of(sid,token))) {
            assertEquals(original,db.status());
            assertThrows(java.sql.SQLException.class, () -> db.fail(false));
            base = "http://127.0.0.1:"+http.port();
            http.start();
            var list = JsonParser.parseString(request("/dealers",null,null).body()).getAsJsonObject();
            assertEquals("HISTORICAL",list.get("mode").getAsString());
            assertEquals(c.hallId(),list.get("hallId").getAsString());
            var page = JsonParser.parseString(request("/dealer/orders?after=3",token,null).body()).getAsJsonObject();
            assertEquals(list.get("snapshotId"),page.get("snapshotId"));
            assertEquals(sid,page.get("dealerSid").getAsString());
            assertEquals(3,page.get("after").getAsLong());
            assertTrue(page.get("ordersOnly").getAsBoolean());
            assertEquals(2,page.get("total").getAsLong());
            assertEquals(0,page.getAsJsonArray("entries").size());
            var history = JsonParser.parseString(request("/dealers/"+sid+"/history",null,null).body()).getAsJsonObject();
            assertEquals(3,history.get("total").getAsLong());
            assertEquals(405,request("/payments/notify",null,"{}").statusCode());
        }
        try (Ledger db = Ledger.replay(path,c)) { assertEquals(original,db.status()); }
        Path capture = dir.resolve("capture.db");
        try (Ledger db = new Ledger(capture,c)) { LedgerTest.scan(db); }
        assertThrows(IllegalArgumentException.class, () -> Ledger.replay(capture,c));
    }

    private static int rawStatus(int port, String hostHeader) throws IOException {
        return rawStatus(port, hostHeader, "GET", "/health");
    }

    private static int rawStatus(int port, String hostHeader, String method, String path) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(4000);
            String request = method + " " + path + " HTTP/1.1\r\n" + (method.equals("POST") ? "Content-Length: 0\r\n" : "") + (hostHeader == null ? "" : "Host: " + hostHeader + "\r\n")
                    + "Connection: close\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            String status = new BufferedReader(new InputStreamReader(socket.getInputStream())).readLine();
            return status == null ? -1 : Integer.parseInt(status.split(" ")[1]);
        }
    }

    @Test void onlyLoopbackHostNamesAreServed() throws Exception {
        try (Ledger db = new Ledger(dir.resolve("db"),LedgerTest.config());
             HallHttp http = new HallHttp(db,0,Map.of())) {
            http.start();
            int port = http.port();
            assertEquals(200, rawStatus(port, "127.0.0.1:" + port));
            assertEquals(200, rawStatus(port, "LOCALHOST:" + port));
            assertEquals(421, rawStatus(port, "attacker.example:" + port));
            assertEquals(421, rawStatus(port, "127.0.0.1:" + (port + 1)));
            assertEquals(421, rawStatus(port, "127.0.0.1"));
            int missing = rawStatus(port, null);
            assertTrue(missing == 400 || missing == 421, "missing Host gave " + missing);
        }
    }

    @Test void thePublicReaderServesOnlyWalletReadsForItsHost() throws Exception {
        try (Ledger db = new Ledger(dir.resolve("db"),LedgerTest.config());
             HallHttp http = HallHttp.publicReader(db,0,"hall.example.org",null)) {
            http.start();
            int port = http.port();
            String sid = "a".repeat(64), txid = "b".repeat(64);
            assertEquals(200, rawStatus(port, "hall.example.org", "GET", "/health"));
            assertEquals(200, rawStatus(port, "hall.example.org", "GET", "/dealers"));
            assertEquals(200, rawStatus(port, "hall.example.org", "GET", "/payments/FCH/" + txid));
            assertEquals(200, rawStatus(port, "hall.example.org", "GET", "/dealers/" + db.config().dealers().get(0).sid() + "/history"));
            assertEquals(421, rawStatus(port, "attacker.example", "GET", "/dealers"));
            // Nothing a dealer or the owner uses.
            for (String path : new String[]{"/monitor", "/dealer/orders", "/payments/notify", "/dealers/x/history", "/payments/LTC/" + txid})
                assertEquals(404, rawStatus(port, "hall.example.org", "GET", path), path);
            assertEquals(405, rawStatus(port, "hall.example.org", "POST", "/dealer/deliveries"));
            assertEquals(405, rawStatus(port, "hall.example.org", "POST", "/payments/notify"));
        }
        assertThrows(IllegalArgumentException.class, () -> HallHttp.publicReader(null, 0, "not a host", null));
    }

    @Test void untrustedHintsNeverCreateOrdersOrAffectTheScanner() throws Exception {
        Config c = LedgerTest.config();
        String sid = c.dealers().get(0).sid();
        try (Ledger db = new Ledger(dir.resolve("db"),c);
             HallHttp http = new HallHttp(db,0,Map.of(),Clock.fixed(Instant.EPOCH,ZoneOffset.UTC))) {
            base="http://127.0.0.1:"+http.port();
            http.start();
            String path="/payments/notify";
            String txid=digest("unsolicited");
            String hint=JSON.toJson(Map.of("network","FCH","txid",txid));
            assertEquals(400,request(path,null,JSON.toJson(Map.of("network","FCH","txid",txid,"amount","100"))).statusCode());
            assertEquals(413,request(path,null,"x".repeat(600)).statusCode());
            for (int i=0;i<58;i++) {
                var r = request(path,null,hint);
                assertEquals(202,r.statusCode());
                assertEquals(i>0,JsonParser.parseString(r.body()).getAsJsonObject().get("duplicate").getAsBoolean());
            }
            assertEquals(429,request(path,null,hint).statusCode());
            assertEquals(c.start(),db.status().tips());
            assertTrue(db.page(sid,0,50,false).entries().isEmpty());
            LedgerTest.scan(db);
            assertTrue(db.payments(Network.FCH,txid).isEmpty());
            assertEquals(2,db.page(sid,0,50,true).entries().size());
            assertEquals(401,request("/dealer/orders",token,null).statusCode());
        }
    }

    @Test void oneScanCoversBothDealersAndTokensCannotSwitchFeeds() throws Exception {
        Config example = LedgerTest.config();
        Dealer one = example.dealers().get(0);
        Side side = new Side("second","second-vault","second-recovery",0,0,0,1, 1, 546,2000);
        Dealer two = new Dealer(digest("dealer2"),one.owner(),example.hallId(),digest("rev2"),15,5,side,side);
        Config c = new Config(example.hallId(),example.allowedOwners(),example.start(),List.of(one,two));
        String other = digest("second token");
        try (Ledger db = new Ledger(dir.resolve("db"),c);
             HallHttp http = new HallHttp(db,0,Map.of(one.sid(),token,two.sid(),other))) {
            Source fch = (h,addresses) -> {
                assertEquals(6,addresses.size());
                Head next = new Head(100,digest("next"));
                Movement credit = new Movement(digest("second payment"),1,List.of(),
                        List.of(new Leg(0,side.dealer(),50000)));
                return new Window(h,next,List.of(new Frame(next,h.hash(),1000,List.of(credit))));
            };
            assertEquals(Coverage.COMPLETE,new HallScanner(db,fch,LedgerTest.bch(c)).scan().coverage());
            base="http://127.0.0.1:"+http.port();
            http.start();
            String feed="/dealer/orders";
            var first = JSON.fromJson(request(feed,token,null).body(),Page.class);
            var second = JSON.fromJson(request(feed,other,null).body(),Page.class);
            assertEquals(List.of(one.sid()),first.entries().stream().map(e->e.event().sid()).toList());
            assertEquals(List.of(two.sid()),second.entries().stream().map(e->e.event().sid()).toList());
            assertEquals(400,request(feed+"?sid="+two.sid(),token,null).statusCode());
        }
    }
}
