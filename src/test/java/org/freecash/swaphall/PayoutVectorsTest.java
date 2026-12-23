package org.freecash.swaphall;

import com.google.gson.*;
import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Replays MySwap protocols/payout-vectors.json (copied to examples/): payouts from MySwap's own
 * signer must pass SignedSpend's bitcoinj and FC-JDK checks, spend only the dealer key and pay
 * exactly 1 unit per byte.
 */
class PayoutVectorsTest {
    @Test void dealerPayoutsVerifyIndependently() throws Exception {
        JsonObject v = JsonParser.parseString(Files.readString(Path.of("examples/payout-vectors.json"))).getAsJsonObject();
        String dealer = v.getAsJsonObject("dealer").get("publicKey").getAsString();
        assertEquals(v.getAsJsonObject("dealer").get("script").getAsString(), SignedSpend.script(dealer));
        Map<String,String> parents = new HashMap<>();
        for (JsonElement p : v.getAsJsonArray("parents"))
            parents.put(p.getAsJsonObject().get("txid").getAsString(), p.getAsJsonObject().get("raw").getAsString());
        int n = 0;
        for (JsonElement e : v.getAsJsonArray("cases")) {
            JsonObject c = e.getAsJsonObject();
            String name = c.get("network").getAsString() + " " + c.get("name").getAsString();
            var tx = SignedSpend.decode(c.get("txid").getAsString(), c.get("raw").getAsString());
            SignedSpend.Spend spend = SignedSpend.verify(tx, parents);
            assertEquals(Integer.parseInt(c.get("inputs").getAsString()), spend.keys().size(), name);
            assertTrue(spend.keys().stream().allMatch(dealer::equals), name);
            long size = c.get("raw").getAsString().length() / 2;
            assertEquals(Long.parseLong(c.get("size").getAsString()), size, name);
            assertEquals(size, spend.fee(), name + ": 1 unit per byte");
            List<SignedSpend.Output> expected = new ArrayList<>();
            for (JsonElement o : c.getAsJsonArray("outputs"))
                expected.add(new SignedSpend.Output(Long.parseLong(o.getAsJsonObject().get("amount").getAsString()),
                        o.getAsJsonObject().get("script").getAsString()));
            assertEquals(expected, spend.outputs(), name);
            // One flipped signature byte must fail.
            String raw = c.get("raw").getAsString();
            // Byte 50 lies inside the first input's Schnorr signature (bytes 43 to 106).
            int at = 100;
            String bad = raw.substring(0, at) + (raw.charAt(at) == '0' ? '1' : '0') + raw.substring(at + 1);
            var tampered = SignedSpend.decode(BlockProof.hash(HexFormat.of().parseHex(bad)), bad);
            var refused = assertThrows(RuntimeException.class, () -> SignedSpend.verify(tampered, parents), name);
            assertEquals("Invalid input signature", refused.getMessage(), name);
            n++;
        }
        assertEquals(6, n);
    }
}
