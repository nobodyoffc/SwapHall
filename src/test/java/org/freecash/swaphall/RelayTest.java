package org.freecash.swaphall;

import static org.junit.jupiter.api.Assertions.*;
import static org.freecash.swaphall.Model.*;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The relay's check, on the rehearsal's real settlements: the BCH payout and the FCH refund. */
class RelayTest {
    static final String PILOT = "2a3bc14e2d23bf67b3eec8a844218d02720945d335acb77dd64d5ba0e2c2af5a";
    static final String PAPER = "562c7edd45245802a76b32966589c924f3d55cb688c27279643af2219be36f68";
    static final String HALL = "087c9109a8770511e51aa8d0d4a001e4ecefcd7dc3147315517732db0ad85c7b";
    /** Payout 3671297d…f3be: 4,456 BCH units for FCH deposit 490ed829…:0, under the paper SID. */
    static final String PAYOUT = "0200000001fa80c7eb601591eb65923edbf42107358ec2f276053e0074110c2f4b3c0fe52e000000006441c543838169b8eae58c5beb42931f5aa1593705d55daf3993f4279a4ff7f1eb40bc5117a947fba9aa287149b183ac32c8c1b56e9dc139a434f7fc25cbef876c89412102068a40c8584750e8044e59efe8265b35e29eb2adf1721f9a15585cb595b86184ffffffff0368110000000000001976a914c8b33d06eb533b4277ccde8c2ee85ff622c7896e88ac12740100000000001976a9148d721ef5fcae742dd85940a326f4c5352179812c88ac0000000000000000426a403864326163613834386366643636666338343739383864633265333138316666303739346432616662303936656235306266353539333136326135643734663400000000";
    /** Refund 8d0e8718…d89c: 99,000 FCH units for FCH deposit 2f3ecaf5…:0, under the published SID. */
    static final String REFUND = "0200000001ba06423d41ed52cb448ae305bafa6983e00e16a482f3b2c9a538f218f5ca3e2f0000000064412df393795f107a85ba4039d3ac9378993781e3ec9912a285b7ed5a9a37c6a67faafd0c32f7ae58884721b9394f60336e323e82e9814301ebf58630162f1774ec412102068a40c8584750e8044e59efe8265b35e29eb2adf1721f9a15585cb595b86184ffffffff02b8820100000000001976a914c8b33d06eb533b4277ccde8c2ee85ff622c7896e88ac0000000000000000426a406638313164663763633661383765326566393632366334353039613632636139626539396239316230626331383837343239656536383265383862653237383800000000";

    static Config config(String sid) {
        Side fch = new Side("FJj1T7RBXhgd2n7j1RKgYSNKHitzJPs2m1", "FFacZuUKadWWwuUxTSemxnEnF3RzQn1Equ",
                "FJXMAgh64Q2rn25vGP4LZXtkNGn8ronPZU", 1, 0, 0, 30,  1,  546, 2000);
        Side bch = new Side("qzxhy8h4ljh8gtwct9q2xfh5c56jz7vp9sdk6ymw36", "qp40x5rj2jz7cp3s0keqtnu7t0uk4txndgmmnqe7n4",
                "qz9nm95s4kg2kuz88gug67h0a79wk5vu8ykvsnseyu", 1, 0, 0, 10,  1,  546, 2000);
        Dealer d = new Dealer(sid, "FJYN3D7x4yiLF692WUAe7Vfo2nQpYDNrC7", HALL,
                "d687326e3a63c4cf8d561ea72015a87e8f5ad848a250f199f8a35a0f8da98121", 20, 5, fch, bch);
        Head start = new Head(1, "00".repeat(32));
        return new Config(HALL, List.of(d.owner()), new Tips(start, start), List.of(d));
    }
    static Event order(String sid, String txid) {
        return new Event(sid + "|FCH|" + txid + "|0", sid, Network.FCH, txid, 0, 1, new Head(1, "00".repeat(32)),
                1, 1, 1, Kind.PAYMENT, "d687326e3a63c4cf8d561ea72015a87e8f5ad848a250f199f8a35a0f8da98121", 1000);
    }
    static final Event PAID = order(PAPER, "490ed8294cdb93cc0c517c145c505097e204406a8f8c9a54e78588def6b5737d");
    static final Event REFUNDED = order(PILOT, "2f3ecaf518f238a5c9b2f382a4160ee08369faba05e38a44cb52ed413d4206ba");
    static Relay.Request req(Network n, Event o, Relay.Action a, String raw) { return new Relay.Request(n, o.id(), a, raw); }

    @Test void theRehearsalSettlementsPass() {
        var pay = Relay.check(config(PAPER), PAID, req(Network.BCH, PAID, Relay.Action.PAY, PAYOUT));
        assertEquals("3671297d46c6577ef0d3e133e0833882e9173109a84aa907a5c3dd3096cdf3be", pay.txid());
        assertEquals(4456, pay.amount());
        var refund = Relay.check(config(PILOT), REFUNDED, req(Network.FCH, REFUNDED, Relay.Action.REFUND, REFUND));
        assertEquals("8d0e871867bc7db1c4be7607f2bf90ae628b41f31ac039095658cb941d4bd89c", refund.txid());
        assertEquals(99000, refund.amount());
    }

    @Test void afterAKeyChangeTheOldKeysSignatureIsRefused() {
        // The rehearsal refund was signed by FJj1T7…; with that address only previous, it no longer relays.
        Config c = config(PILOT);
        Dealer d = c.dealers().get(0);
        Side f = d.fch(), b = d.bch();
        String hash = "11".repeat(20);
        Side fch = new Side(core.crypto.KeyTools.hash160ToFchAddr(java.util.HexFormat.of().parseHex(hash)), f.vault(), f.recovery(), 0, 0, 0, 30, 1, 546, 2000,
                List.of(new Previous(f.dealer(), 1, 5)));
        Side bch = new Side(core.crypto.KeyTools.hash160ToBchBech32Addr(java.util.HexFormat.of().parseHex(hash)), b.vault(), b.recovery(), 0, 0, 0, 10, 1, 546, 2000,
                List.of(new Previous(b.dealer(), 1, 5)));
        Dealer moved = new Dealer(d.sid(), d.owner(), d.swapHallId(), d.revision(), 20, 5, fch, bch);
        Config after = new Config(c.hallId(), c.allowedOwners(), c.start(), List.of(moved));
        var e = assertThrows(IllegalArgumentException.class,
                () -> Relay.check(after, REFUNDED, req(Network.FCH, REFUNDED, Relay.Action.REFUND, REFUND)));
        assertEquals("An input is not signed by the dealer key", e.getMessage());
    }

    @Test void theWatchConfigAcceptsPairedPreviousAddressesOnly(@TempDir Path dir) throws Exception {
        Config c = config(PILOT);
        Dealer d = c.dealers().get(0);
        String hash = "11".repeat(20);
        Side fch = new Side(core.crypto.KeyTools.hash160ToFchAddr(java.util.HexFormat.of().parseHex(hash)), d.fch().vault(), d.fch().recovery(), 0, 0, 0, 30, 1, 546, 2000,
                List.of(new Previous(d.fch().dealer(), 1, 5)));
        Side bch = new Side(core.crypto.KeyTools.hash160ToBchBech32Addr(java.util.HexFormat.of().parseHex(hash)), d.bch().vault(), d.bch().recovery(), 0, 0, 0, 10, 1, 546, 2000,
                List.of(new Previous(d.bch().dealer(), 1, 5)));
        Config after = new Config(c.hallId(), c.allowedOwners(), c.start(),
                List.of(new Dealer(d.sid(), d.owner(), d.swapHallId(), d.revision(), 20, 5, fch, bch)));
        String json = JSON.toJson(after);
        Files.writeString(dir.resolve("hall.json"), json);
        assertEquals(after, Monitor.readWatch(dir));
        Files.writeString(dir.resolve("hall.json"), json.replace("\"sweptAt\":5", "\"until\":5"));
        assertThrows(IllegalArgumentException.class, () -> Monitor.readWatch(dir));
        // The BCH previous address is the current FCH one's pair: not paired with the FCH previous address.
        Files.writeString(dir.resolve("hall.json"), json.replace(d.bch().dealer(), bch.dealer()).replaceFirst(
                "\"dealer\":\"" + bch.dealer() + "\"", "\"dealer\":\"" + d.bch().dealer() + "\""));
        assertThrows(RuntimeException.class, () -> Monitor.readWatch(dir));
    }

    @Test void anythingElseIsRefused() {
        Config pilot = config(PILOT);
        // Another action's reference, the wrong chain, another order, a hold to a customer.
        assertThrows(IllegalArgumentException.class, () -> Relay.check(pilot, REFUNDED, req(Network.FCH, REFUNDED, Relay.Action.PAY, REFUND)));
        assertThrows(IllegalArgumentException.class, () -> Relay.check(pilot, REFUNDED, req(Network.BCH, REFUNDED, Relay.Action.REFUND, REFUND)));
        Event other = order(PILOT, "11".repeat(32));
        assertThrows(IllegalArgumentException.class, () -> Relay.check(pilot, other, req(Network.FCH, other, Relay.Action.REFUND, REFUND)));
        assertThrows(IllegalArgumentException.class, () -> Relay.check(pilot, REFUNDED, req(Network.FCH, REFUNDED, Relay.Action.HOLD, REFUND)));
        // The payout under another SID's order ID: its reference does not match.
        Event renamed = order(PILOT, "490ed8294cdb93cc0c517c145c505097e204406a8f8c9a54e78588def6b5737d");
        assertThrows(IllegalArgumentException.class, () -> Relay.check(pilot, renamed, req(Network.BCH, renamed, Relay.Action.PAY, PAYOUT)));
        // A request naming one order but checked against another.
        assertThrows(IllegalArgumentException.class, () -> Relay.check(pilot, REFUNDED,
                new Relay.Request(Network.FCH, other.id(), Relay.Action.REFUND, REFUND)));
    }

    @Test void aMalformedRequestIsRefused() {
        var json = new com.google.gson.JsonObject();
        json.addProperty("network", "FCH"); json.addProperty("order", REFUNDED.id());
        json.addProperty("action", "refund"); json.addProperty("rawTx", REFUND.toUpperCase());
        assertThrows(IllegalArgumentException.class, () -> Relay.parse(json));
        json.addProperty("rawTx", REFUND);
        assertEquals(Relay.Action.REFUND, Relay.parse(json).action());
        json.addProperty("extra", "x");
        assertThrows(IllegalArgumentException.class, () -> Relay.parse(json));
    }

    @Test void theOutcomeIsLoggedAndAWrongReplyIsNotARelay(@TempDir Path dir) throws Exception {
        Path log = dir.resolve("relays.jsonl");
        var ok = Relay.relay(config(PILOT), REFUNDED, req(Network.FCH, REFUNDED, Relay.Action.REFUND, REFUND),
                (n, raw) -> "8d0e871867bc7db1c4be7607f2bf90ae628b41f31ac039095658cb941d4bd89c", log);
        assertEquals(true, ok.get("relayed"));
        var wrong = Relay.relay(config(PILOT), REFUNDED, req(Network.FCH, REFUNDED, Relay.Action.REFUND, REFUND),
                (n, raw) -> "00".repeat(32), log);
        assertEquals(false, wrong.get("relayed"));
        var failed = Relay.relay(config(PILOT), REFUNDED, req(Network.FCH, REFUNDED, Relay.Action.REFUND, REFUND),
                (n, raw) -> { throw new java.io.IOException("down"); }, log);
        assertEquals(false, failed.get("relayed"));
        assertEquals(3, Files.readAllLines(log).size());
    }
}
