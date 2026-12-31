package org.freecash.swaphall;

import fapi.FapiCode;
import fapi.message.FapiRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** Free reads are rate-limited per peer and in all; the dealers' calls are not. */
class SwapComponentTest {
    @TempDir Path dir;

    @Test void freeReadsAreLimitedPerPeerAndInAllButDealerCallsAreNot() throws Exception {
        AtomicLong now = new AtomicLong(60_000L * 1000);
        String dealer = FudpDeliveryTest.fid(FudpDeliveryTest.key());
        try (Ledger db = new Ledger(dir.resolve("db"), LedgerTest.config());
             HallHttp reads = new HallHttp(db, 0, Map.of())) {
            LedgerTest.scan(db);
            var c = new SwapComponent(FudpDeliveryTest.config(dealer), reads,
                    (sid, body) -> new HallHttp.Response(200, Map.of("relayed", true)), () -> true, now::get);
            FapiRequest health = FapiRequest.operation("swap_hall.health", Map.of());
            for (int i = 0; i < SwapComponent.PER_PEER_PER_MINUTE; i++)
                assertEquals(FapiCode.SUCCESS, c.handleRequest(health, "peer-a").getCode());
            assertEquals(FapiCode.TOO_MANY_REQUESTS, c.handleRequest(health, "peer-a").getCode());
            assertEquals(FapiCode.SUCCESS, c.handleRequest(health, "peer-b").getCode(), "another peer has its own budget");
            // A dealer's own calls are never refused for others' traffic.
            for (int i = 0; i < 100; i++)
                assertEquals(FapiCode.SUCCESS, c.handleRequest(FapiRequest.operation("swap_hall.status", Map.of()), dealer).getCode());
            now.addAndGet(60_000);
            assertEquals(FapiCode.SUCCESS, c.handleRequest(health, "peer-a").getCode(), "a new minute, a new budget");

            // The hall's own budget caps all free reads together.
            int answered = 0;
            for (int p = 0; p < 20; p++)
                for (int i = 0; i < SwapComponent.PER_PEER_PER_MINUTE; i++)
                    if (c.handleRequest(health, "many-" + p).getCode() == FapiCode.SUCCESS) answered++;
            assertEquals(SwapComponent.ALL_PER_MINUTE - 1, answered);
            // Strangers used up the hall's budget: a registered dealer still watches, within its own share.
            FapiRequest dealers = FapiRequest.operation("swap_hall.dealers", Map.of());
            for (int i = 0; i < SwapComponent.PER_PEER_PER_MINUTE; i++)
                assertEquals(FapiCode.SUCCESS, c.handleRequest(dealers, dealer).getCode());
            assertEquals(FapiCode.TOO_MANY_REQUESTS, c.handleRequest(dealers, dealer).getCode());
        }
    }
}
