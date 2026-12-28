package org.freecash.swaphall;

import fapi.FapiCode;
import fapi.client.FapiClient;
import fapi.message.FapiResponse;
import fudp.message.ResponseMessage;
import fudp.node.FudpNode;
import fudp.node.NodeConfig;
import core.crypto.KeyTools;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.freecash.swaphall.FudpDeliveryTest.*;
import static org.freecash.swaphall.Model.*;
import static org.junit.jupiter.api.Assertions.*;

/** The hall as a FAPI server: wallets read it with FC-JDK's FapiClient, dealers deliver through it. */
class HallFapiTest {
    @TempDir Path dir;

    private FapiClient client(byte[] key, String name, HallFapi hall, byte[] hallKey, int port, String sid) throws Exception {
        var node = new FudpNode(key, new NodeConfig().setPort(0).setDataDir(dir.resolve(name).toString())
                .setAutoAcceptFiles(false).setMaxFileSize(0).setRequestTimeoutMs(8000));
        node.start();
        nodes.add(node);
        node.addPeer(hall.fid(), KeyTools.prikeyToPubkey(hallKey), "127.0.0.1", port);
        return new FapiClient(node, hall.fid(), sid);
    }
    private final List<FudpNode> nodes = new CopyOnWriteArrayList<>();
    private FudpNode dealerNode() { return nodes.get(nodes.size() - 1); }

    @Test void walletsReadForFreeOrAtTheHallsPriceAndOnlyDealersDeliver() throws Exception {
        byte[] hallKey = key(), dealerKey = key(), walletKey = key();
        Config dealers = config(fid(dealerKey));
        var seen = new CopyOnWriteArrayList<String>();
        int port = freePort();
        try (Ledger db = new Ledger(dir.resolve("db"), LedgerTest.config());
             HallHttp reads = new HallHttp(db, 0, Map.of());
             HallFapi hall = new HallFapi(dealers, hallKey, port, dir.resolve("hall"), reads, (sid, body) -> {
                 seen.add(sid + " " + new String(body, UTF_8));
                 return new HallHttp.Response(200, Map.of("relayed", true));
             }, () -> true, "0.001", () -> 3_585_000L, null)) {
            LedgerTest.scan(db);
            hall.start();
            String sid = dealers.hallId();
            String listed = LedgerTest.config().dealers().get(0).sid();
            try {
                FapiClient wallet = client(walletKey, "wallet", hall, hallKey, port, sid);
                FapiResponse health = wallet.simple("swap_hall.health");
                assertEquals(FapiCode.SUCCESS, health.getCode(), health.getMessage());
                // What goes on the wire keeps whole numbers whole (the test client reads them as doubles).
                var component = new SwapComponent(dealers, reads, (x, y) -> null, () -> true);
                String wire = component.handleRequest(fapi.message.FapiRequest.operation("swap_hall.health", Map.of()), "x").toJson();
                assertTrue(wire.matches(".*\"height\":[0-9]+[,}].*"), "heights stay whole numbers: " + wire);
                FapiResponse list = wallet.simple("swap_hall.dealers");
                assertEquals(FapiCode.SUCCESS, list.getCode(), list.getMessage());
                assertTrue(JSON.toJson(list.getData()).contains(listed));
                assertTrue(list.getCharged() == null || list.getCharged() == 0L);

                // A priced read: a new wallet with no balance is asked to pay, as on any FAPI server.
                FapiResponse history = wallet.operation("swap_hall.history", Map.of("sid", listed, "limit", "10"));
                assertEquals(FapiCode.PAYMENT_REQUIRED, history.getCode(), history.getMessage());

                assertEquals(403, wallet.operation("swap_hall.status", Map.of()).getCode());
                assertEquals(403, wallet.operation("swap_hall.deliver", Map.of("order", "x")).getCode());
                // A payment lookup is free: a malformed one is refused, an unknown one is not found.
                assertEquals(400, wallet.operation("swap_hall.payment", Map.of("network", "ETH", "txid", "00")).getCode());
                FapiResponse unknown = wallet.operation("swap_hall.payment", Map.of("network", "FCH", "txid", "ab".repeat(32)));
                assertNotEquals(FapiCode.PAYMENT_REQUIRED, unknown.getCode(), unknown.getMessage());
                assertTrue(seen.isEmpty());

                // A wallet that knows only the address learns the hall's SID and key from its pong.
                var probe = new FudpNode(key(), new NodeConfig().setPort(0).setDataDir(dir.resolve("probe").toString())
                        .setAutoAcceptFiles(false).setMaxFileSize(0).setRequestTimeoutMs(8000));
                probe.start();
                nodes.add(probe);
                FapiClient found = FapiClient.bootstrapFromUrl(probe, "fudp://127.0.0.1:" + port, null, 4500, 4500);
                assertNotNull(found, "the hall advertises its service");
                assertEquals(hall.fid(), found.getServicePeerId());
                assertEquals(sid, found.getServiceSid());
                assertEquals(FapiCode.SUCCESS, found.simple("swap_hall.health").getCode());

                FapiClient dealer = client(dealerKey, "dealer", hall, hallKey, port, sid);
                FapiResponse status = dealer.simple("swap_hall.status");
                assertEquals(FapiCode.SUCCESS, status.getCode(), status.getMessage());
                String s = JSON.toJson(status.getData());
                assertTrue(s.contains(RelayTest.PILOT) && s.contains(fid(dealerKey)) && s.contains("\"serving\":true"), s);
                FapiResponse delivered = dealer.operation("swap_hall.deliver", Map.of("order", "x"));
                assertEquals(FapiCode.SUCCESS, delivered.getCode(), delivered.getMessage());
                assertEquals(List.of(RelayTest.PILOT + " {\"order\":\"x\"}"), seen);

                // The phone's older service still reaches the same check on the same node and key.
                ResponseMessage legacy = dealerNode().request(hall.fid(), FudpDelivery.SERVICE, "{\"order\":\"y\"}".getBytes(UTF_8))
                        .get(15, TimeUnit.SECONDS);
                assertEquals(ResponseMessage.STATUS_SUCCESS, legacy.getStatusCode());
                assertEquals(2, seen.size());
            } finally {
                for (FudpNode n : nodes) n.stop();
            }
        }
    }
}
