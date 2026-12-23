package org.freecash.swaphall;

import com.google.gson.*;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.freecash.swaphall.Model.referenceScript;

/** Shared MySwap/1 settlement references. The file is a copy of MySwap protocols/wallet-status-vectors.json. */
class WalletStatusVectorsTest {
    @Test void settlementReferencesMatchAllSevenAssets() throws Exception {
        JsonArray vectors = JsonParser.parseString(Files.readString(Path.of("examples/wallet-status-vectors.json")))
                .getAsJsonObject().getAsJsonArray("vectors");
        assertEquals(7, vectors.size());
        for (JsonElement e : vectors) {
            JsonObject v = e.getAsJsonObject();
            String id = String.join("|", v.get("dealerSid").getAsString(), v.get("asset").getAsString(),
                    v.get("txid").getAsString(), v.get("selector").getAsString());
            // The audit recognises each settlement by its 32-byte OP_RETURN reference.
            Map<String, String> expected = new HashMap<>();
            for (String action : List.of("pay", "hold", "refund"))
                expected.put(referenceScript(v.get(action).getAsString()), action);
            assertEquals(expected, new SettlementAudit.Order(null, id, 0, null, null).references(), id);
        }
    }
}
