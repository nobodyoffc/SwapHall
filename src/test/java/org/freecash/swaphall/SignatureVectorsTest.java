package org.freecash.swaphall;

import com.google.gson.*;
import core.crypto.KeyTools;
import org.junit.jupiter.api.Test;
import shade.bitcoinj159.core.Transaction;

import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Replays MySwap protocols/signature-vectors.json (copied to examples/) through SignedSpend and FC-JDK.
 * The keys are the published secp256k1 test keys 1 to 5. This test only verifies; it never signs.
 */
class SignatureVectorsTest {
    private static JsonObject file() throws Exception {
        return JsonParser.parseString(Files.readString(Path.of("examples/signature-vectors.json"))).getAsJsonObject();
    }

    @Test void addressesAndScriptsComeFromTheSameKeyOnBothChains() throws Exception {
        JsonArray keys = file().getAsJsonArray("keys");
        assertEquals(5, keys.size());
        for (JsonElement e : keys) {
            JsonObject k = e.getAsJsonObject();
            String pub = k.get("publicKey").getAsString();
            String fid = SignedSpend.fid(pub);
            assertEquals(k.get("FCH").getAsString(), fid, k.get("role").getAsString());
            assertEquals(k.get("script").getAsString(), SignedSpend.script(pub));
            assertEquals(k.get("hash160").getAsString(), HexFormat.of().formatHex(KeyTools.addrToHash160(fid)));
            assertEquals(k.get("BCH").getAsString(),
                    "bitcoincash:" + KeyTools.hash160ToBchBech32Addr(KeyTools.addrToHash160(fid)));
        }
    }

    @Test void acceptsAndRefusesExactlyAsTheVectorsSay() throws Exception {
        JsonObject f = file();
        Map<String,String> parents = new HashMap<>();
        for (JsonElement e : f.getAsJsonArray("parents"))
            parents.put(e.getAsJsonObject().get("txid").getAsString(), e.getAsJsonObject().get("raw").getAsString());
        Set<String> internal = new HashSet<>();
        for (JsonElement e : f.getAsJsonArray("keys")) {
            String role = e.getAsJsonObject().get("role").getAsString();
            if (Set.of("dealer","vault","recovery").contains(role)) internal.add(e.getAsJsonObject().get("publicKey").getAsString());
        }
        int accepted = 0, refused = 0;
        for (JsonElement e : f.getAsJsonArray("cases")) {
            JsonObject c = e.getAsJsonObject(), expect = c.getAsJsonObject("expect");
            String name = c.get("network").getAsString() + " " + c.get("name").getAsString();
            Transaction tx = SignedSpend.decode(c.get("txid").getAsString(), c.get("raw").getAsString());
            if (expect.has("refused")) {
                Class<? extends RuntimeException> kind = expect.get("refused").getAsString().equals("missing")
                        ? EvidenceAudit.Missing.class : EvidenceAudit.Conflict.class;
                RuntimeException r = assertThrows(kind, () -> SignedSpend.verify(tx, parents), name);
                assertEquals(expect.get("message").getAsString(), r.getMessage(), name);
                refused++;
                continue;
            }
            SignedSpend.Spend spend = SignedSpend.verify(tx, parents);
            List<String> keys = new ArrayList<>();
            expect.getAsJsonArray("keys").forEach(k -> keys.add(k.getAsString()));
            assertEquals(keys, spend.keys(), name);
            assertEquals(expect.get("fee").getAsLong(), spend.fee(), name);
            JsonArray outs = expect.getAsJsonArray("outputs");
            assertEquals(outs.size(), spend.outputs().size(), name);
            for (int i = 0; i < outs.size(); i++) {
                assertEquals(outs.get(i).getAsJsonObject().get("amount").getAsLong(), spend.outputs().get(i).amount(), name);
                assertEquals(outs.get(i).getAsJsonObject().get("script").getAsString(), spend.outputs().get(i).script(), name);
            }
            // The audit's rule: a dealer, vault or Recovery key among the inputs is never a customer deposit.
            assertEquals(c.get("name").getAsString().equals("dealer-input"),
                    !Collections.disjoint(internal, spend.keys()), name);
            accepted++;
        }
        assertEquals(6, accepted);
        assertEquals(10, refused);
    }
}
