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
                Map.of("fchOwner", 0L, "fchHall", 0L, "bchOwner", 0L, "bchHall", 0L), 20, 5);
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

    @Test void aMissingTransactionRefusesTheView() {
        assertThrows(Missing.class, () -> ChainView.build(settings(), chain(Network.FCH, false), chain(Network.BCH, true)));
    }
}
