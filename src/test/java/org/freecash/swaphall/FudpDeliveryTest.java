package org.freecash.swaphall;

import core.crypto.KeyTools;
import fudp.message.ResponseMessage;
import fudp.node.FudpNode;
import fudp.node.NodeConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.DatagramSocket;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.freecash.swaphall.Model.*;
import static org.junit.jupiter.api.Assertions.*;

/** Over FUDP the hall takes a delivery only from a configured dealer's own key. */
class FudpDeliveryTest {
    @TempDir Path dir;

    static byte[] key() { byte[] k = new byte[32]; new SecureRandom().nextBytes(k); return k; }
    static String fid(byte[] key) { return KeyTools.pubkeyToFchAddr(KeyTools.prikeyToPubkey(key)); }
    static int freePort() throws Exception { try (var s = new DatagramSocket(0)) { return s.getLocalPort(); } }

    static Config config(String dealerFid) {
        Config base = RelayTest.config(RelayTest.PILOT);
        Dealer d = base.dealers().get(0);
        Side f = d.fch();
        Side fch = new Side(dealerFid, f.vault(), f.recovery(), f.openingDealer(), f.openingVault(), f.openingRecovery(),
                f.confirmations(), f.feeRate(), f.minOutput(), f.exposureBps());
        Dealer dealer = new Dealer(d.sid(), d.owner(), d.swapHallId(), d.revision(), d.swapBps(), d.hallBps(), fch, d.bch());
        return new Config(base.hallId(), base.allowedOwners(), base.start(), List.of(dealer));
    }

    private ResponseMessage ask(byte[] clientKey, String name, FudpDelivery hall, byte[] hallKey, int port,
                                String service, byte[] body) throws Exception {
        var node = new FudpNode(clientKey, new NodeConfig().setPort(0).setDataDir(dir.resolve(name).toString())
                .setAutoAcceptFiles(false).setMaxFileSize(0).setRequestTimeoutMs(8000));
        node.start();
        try {
            node.addPeer(hall.fid(), KeyTools.prikeyToPubkey(hallKey), "127.0.0.1", port);
            return node.request(hall.fid(), service, body).get(15, TimeUnit.SECONDS);
        } finally {
            node.stop();
        }
    }

    @Test void onlyAConfiguredDealerKeyIsHeard() throws Exception {
        byte[] hallKey = key(), dealerKey = key(), strangerKey = key();
        var seen = new CopyOnWriteArrayList<String>();
        int port = freePort();
        try (var hall = new FudpDelivery(config(fid(dealerKey)), hallKey, port, dir.resolve("hall"), (sid, body) -> {
            seen.add(sid + " " + new String(body, UTF_8));
            return new HallHttp.Response(200, Map.of("relayed", true));
        }, () -> true)) {
            hall.start();
            assertEquals(fid(hallKey), hall.fid());

            var ok = ask(dealerKey, "dealer", hall, hallKey, port, FudpDelivery.SERVICE, "{\"order\":\"x\"}".getBytes(UTF_8));
            assertEquals(ResponseMessage.STATUS_SUCCESS, ok.getStatusCode());
            assertTrue(new String(ok.getData(), UTF_8).contains("\"code\":200"));
            assertEquals(List.of(RelayTest.PILOT + " {\"order\":\"x\"}"), seen);

            var stranger = ask(strangerKey, "stranger", hall, hallKey, port, FudpDelivery.SERVICE, "{}".getBytes(UTF_8));
            assertEquals(403, stranger.getStatusCode());

            var other = ask(dealerKey, "dealer2", hall, hallKey, port, "base.search", "{}".getBytes(UTF_8));
            assertEquals(404, other.getStatusCode());
            assertEquals(1, seen.size(), "Only the dealer's delivery reached the relay check");

            var status = ask(dealerKey, "dealer3", hall, hallKey, port, FudpDelivery.STATUS, new byte[0]);
            assertEquals(ResponseMessage.STATUS_SUCCESS, status.getStatusCode());
            String text = new String(status.getData(), UTF_8);
            assertTrue(text.contains(RelayTest.PILOT) && text.contains(fid(dealerKey)) && text.contains("\"serving\":true"), text);
            assertEquals(403, ask(strangerKey, "stranger2", hall, hallKey, port, FudpDelivery.STATUS, new byte[0]).getStatusCode());
            assertEquals(1, seen.size());
        }
    }
}
