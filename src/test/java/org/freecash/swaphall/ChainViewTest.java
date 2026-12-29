package org.freecash.swaphall;

import com.google.gson.*;
import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.util.*;
import static org.freecash.swaphall.AuditArchive.*;
import static org.freecash.swaphall.EvidenceAudit.*;
import static org.freecash.swaphall.Model.*;
import static org.junit.jupiter.api.Assertions.*;

/** The old dealer key's credits and spends from MySwap's signed payout vectors, placed in blocks. */
class ChainViewTest {
    static final JsonObject V = parse();
    static JsonObject parse() {
        try { return JsonParser.parseString(Files.readString(Path.of("examples/payout-vectors.json"))).getAsJsonObject(); }
        catch (Exception e) { throw new AssertionError(e); }
    }
    static final String DEALER = V.getAsJsonObject("dealer").get("publicKey").getAsString();

    static Chain chain(Network n, boolean complete) {
        List<At> positions = new ArrayList<>();
        Map<String,String> raw = new HashMap<>();
        for (JsonElement e : V.getAsJsonArray("parents")) {
            JsonObject p = e.getAsJsonObject();
            if (!p.get("network").getAsString().equals(n.name())) continue;
            positions.add(new At(n, 100, digest("block 100"), 1000, 0, digest("reward 100")));
            positions.add(new At(n, 100, digest("block 100"), 1000, 1, p.get("txid").getAsString()));
            raw.put(p.get("txid").getAsString(), p.get("raw").getAsString());
        }
        int pos = 1;
        for (JsonElement e : V.getAsJsonArray("cases")) {
            JsonObject c = e.getAsJsonObject();
            if (!c.get("network").getAsString().equals(n.name())) continue;
            positions.add(new At(n, 101, digest("block 101"), 1010, pos++, c.get("txid").getAsString()));
            if (complete || pos != 3) raw.put(c.get("txid").getAsString(), c.get("raw").getAsString());
        }
        return new Chain(n, new Head(140, digest("tip " + n)), positions, raw);
    }

    static ChainView.Settings settings() {
        return new ChainView.Settings(digest("service"), DEALER, null, null,
                Map.of("FCH", digest("sweep fch"), "BCH", digest("sweep bch")),
                Map.of("FCH", 1_000L, "BCH", 2_000L),
                Map.of("fchOwner", 0L, "fchHall", 0L, "bchOwner", 0L, "bchHall", 0L), 20, 5, null);
    }

    @Test void leavesOutWhatCameUpToTheStart() {
        ChainView.Settings s = settings();
        var fch = chain(Network.FCH, true);
        long first = fch.positions().get(0).height();
        long later = fch.positions().stream().filter(a -> a.height() > first).count();
        var from = new ChainView.Settings(s.sid(), s.dealerKey(), null, null, s.sweep(), s.vault(), s.fees(), 20, 5, Map.of("FCH", first, "BCH", 1_000_000L));
        JsonObject all = ChainView.build(s, fch, chain(Network.BCH, true)), some = ChainView.build(from, fch, chain(Network.BCH, true));
        for (String k : List.of("credits", "transfers")) for (JsonElement e : some.getAsJsonArray(k)) {
            assertTrue(all.getAsJsonArray(k).contains(e));
            assertTrue(e.toString().contains("FCH"), "BCH had not started");
            assertTrue(e.getAsJsonObject().get("confirmations").getAsInt() < 140 - first + 1);
        }
        assertEquals(later > 0, some.getAsJsonArray("credits").size() + some.getAsJsonArray("transfers").size() > 0);
    }

    @Test void listsEveryDealerCreditAndSpendWithItsDepth() {
        JsonObject view = ChainView.build(settings(), chain(Network.FCH, true), chain(Network.BCH, true));
        // Each parent pays the dealer 22 outputs; each payout spends the dealer key, so its change is no credit.
        assertEquals(44, view.getAsJsonArray("credits").size());
        JsonObject credit = view.getAsJsonArray("credits").get(0).getAsJsonObject();
        assertEquals(41, credit.get("confirmations").getAsInt());
        assertEquals(1_000_000, credit.get("amount").getAsLong());
        JsonArray transfers = view.getAsJsonArray("transfers");
        assertEquals(6, transfers.size());
        for (JsonElement e : V.getAsJsonArray("cases")) {
            JsonObject c = e.getAsJsonObject();
            JsonObject t = null;
            for (JsonElement x : transfers)
                if (x.getAsJsonObject().get("txid").getAsString().equals(c.get("txid").getAsString())) t = x.getAsJsonObject();
            assertNotNull(t);
            assertEquals(c.get("network").getAsString(), t.get("asset").getAsString());
            assertEquals(40, t.get("confirmations").getAsInt());
            assertEquals(Integer.parseInt(c.get("inputs").getAsString()), t.getAsJsonArray("inputs").size());
            assertEquals(c.getAsJsonArray("outputs").size(), t.getAsJsonArray("outputs").size());
            for (int i = 0; i < t.getAsJsonArray("outputs").size(); i++) {
                JsonObject o = t.getAsJsonArray("outputs").get(i).getAsJsonObject(), want = c.getAsJsonArray("outputs").get(i).getAsJsonObject();
                assertEquals(Long.parseLong(want.get("amount").getAsString()), o.get("amount").getAsLong());
                assertEquals(want.get("script").getAsString(), o.get("script").getAsString());
            }
            String parent = null;
            for (JsonElement p : V.getAsJsonArray("parents"))
                if (p.getAsJsonObject().get("network").getAsString().equals(c.get("network").getAsString()))
                    parent = p.getAsJsonObject().get("txid").getAsString();
            assertTrue(t.getAsJsonArray("inputs").get(0).getAsString().startsWith(parent + ":"));
        }
        assertEquals(10, view.getAsJsonObject("depth").get("BCH").getAsInt());
    }

    /** The Merkle path of one leaf, lowest level first, as BlockProof.branch expects it. */
    static List<String> path(List<String> ids, int pos) {
        List<String> level = new ArrayList<>(ids), out = new ArrayList<>();
        while (level.size() > 1) {
            out.add(level.get(Math.min(pos ^ 1, level.size() - 1)));
            List<String> next = new ArrayList<>();
            // These test blocks have power-of-two sizes, so no level repeats its last entry.
            assertEquals(0, level.size() % 2);
            for (int i = 0; i < level.size(); i += 2) next.add(BlockProof.root(List.of(level.get(i), level.get(i + 1))));
            level = next;
            pos >>= 1;
        }
        return out;
    }

    record Block(long height, String header, String hash, List<String> ids) {}
    static Block block(long height, List<String> txs) {
        List<String> ids = new ArrayList<>();
        ids.add(digest("reward " + height));
        ids.addAll(txs);
        String root = BlockProof.root(ids);
        String header = HexFormat.of().formatHex(BlockProof.headerBytes("20000000", digest("parent " + height), root,
                1000 + height, 0x1d00ffff, height));
        return new Block(height, header, BlockProof.rawHeader(header).hash(), ids);
    }

    /** FCH: the parent in block 100, the three payouts in block 120; the complete range is block 120. */
    static final Map<String,String> RAW = new HashMap<>();
    static final Block PARENT, PAYOUTS;
    static {
        String parent = null;
        List<String> payouts = new ArrayList<>();
        for (JsonElement e : V.getAsJsonArray("parents")) if (e.getAsJsonObject().get("network").getAsString().equals("FCH")) {
            parent = e.getAsJsonObject().get("txid").getAsString();
            RAW.put(parent, e.getAsJsonObject().get("raw").getAsString());
        }
        for (JsonElement e : V.getAsJsonArray("cases")) if (e.getAsJsonObject().get("network").getAsString().equals("FCH")) {
            payouts.add(e.getAsJsonObject().get("txid").getAsString());
            RAW.put(e.getAsJsonObject().get("txid").getAsString(), e.getAsJsonObject().get("raw").getAsString());
        }
        PARENT = block(100, List.of(parent));
        PAYOUTS = block(120, payouts);
    }

    static ChainView.History history(String source, Set<String> leaveOut) {
        List<ChainView.Proof> proofs = new ArrayList<>();
        for (Block b : List.of(PARENT, PAYOUTS))
            for (int i = 1; i < b.ids().size(); i++)
                if (!leaveOut.contains(b.ids().get(i)))
                    proofs.add(new ChainView.Proof(b.ids().get(i), b.height(), i, b.header(), path(b.ids(), i)));
        return new ChainView.History(source, proofs, RAW);
    }

    static Chain range() {
        List<At> positions = new ArrayList<>();
        for (int i = 0; i < PAYOUTS.ids().size(); i++)
            positions.add(new At(Network.FCH, 120, PAYOUTS.hash(), 1120, i, PAYOUTS.ids().get(i)));
        return new Chain(Network.FCH, new Head(140, digest("tip")), positions, RAW);
    }

    @Test void provenHistoriesFromTwoSourcesGiveTheSameView() {
        Chain c = ChainView.history(Network.FCH, history("fapi.freecash.org", Set.of()),
                history("fapi.cid.cash", Set.of()), range(), DEALER);
        assertEquals(4, c.positions().size());
        JsonObject view = ChainView.build(settings(), c, chain(Network.BCH, true));
        int fch = 0;
        for (JsonElement t : view.getAsJsonArray("transfers"))
            if (t.getAsJsonObject().get("asset").getAsString().equals("FCH")) {
                fch++;
                assertEquals(21, t.getAsJsonObject().get("confirmations").getAsInt());
            }
        assertEquals(3, fch);
    }

    @Test void historiesMustAgreeAndCoverTheRangeAroundTheSweep() {
        String payout = PAYOUTS.ids().get(2);
        // One source leaves a payout out.
        assertThrows(Conflict.class, () -> ChainView.history(Network.FCH, history("a", Set.of()),
                history("b", Set.of(payout)), range(), DEALER));
        // Both leave it out, but the complete range around the sweep holds it.
        assertThrows(Conflict.class, () -> ChainView.history(Network.FCH, history("a", Set.of(payout)),
                history("b", Set.of(payout)), range(), DEALER));
        // A branch that does not reach the header.
        ChainView.History bad = history("b", Set.of());
        List<ChainView.Proof> proofs = new ArrayList<>(bad.proofs());
        ChainView.Proof first = proofs.get(1);
        proofs.set(1, new ChainView.Proof(first.txid(), first.height(), first.position() == 1 ? 2 : 1,
                first.header(), first.branch()));
        assertThrows(Conflict.class, () -> ChainView.history(Network.FCH, history("a", Set.of()),
                new ChainView.History("b", proofs, RAW), range(), DEALER));
        // One source counted twice.
        assertThrows(Missing.class, () -> ChainView.history(Network.FCH, history("a", Set.of()),
                history(" A ", Set.of()), range(), DEALER));
    }

    @Test void aMissingTransactionRefusesTheView() {
        assertThrows(Missing.class, () -> ChainView.build(settings(), chain(Network.FCH, false), chain(Network.BCH, true)));
    }
}
