package org.freecash.swaphall;

import com.google.gson.*;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.freecash.swaphall.AuditArchive.*;
import static org.freecash.swaphall.EvidenceAudit.*;
import static org.freecash.swaphall.EvidenceAuditTest.*;
import static org.freecash.swaphall.Model.*;
import static org.freecash.swaphall.Model.Network.*;
import static org.freecash.swaphall.SettlementAudit.*;
import static org.freecash.swaphall.SignedSpend.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Replays MySwap protocols/recovery-vectors.json (copied to examples/) through SettlementAudit.
 * Public keys and decoded transfers only. Nothing is signed.
 */
class RecoveryVectorsTest {
    /** Case flags this single-range audit does not decide, with the reason. */
    static final Map<String,String> NOT_AUDIT = Map.of(
            "recipientProvable", "No proof type yet for an alternate customer destination (PLAN open question).",
            "completeCoverage", "Coverage is checked when SettlementAudit.scan builds candidates from a chain, not in evaluate.",
            "previouslyVerifiedRefundRemoved", "Needs comparison with an earlier scan's result; evaluate sees one range.");

    static final String LATER_RECOVERY = "03" + RECOVERY.substring(2);
    // Public keys of the published test private keys 4 and 5. Never fund them.
    static final String OUTSIDER = "02e493dbf1c10d80f3581e4904930b1404cc6c13900ee0758474fa94abe8c4cd13";
    static final String OTHER = "022f8bde4d1a07209355b4a7250a5c5128e88b84bddc619ab7cba8d569b240efe4";

    static String key(String role) {
        return switch (role) {
            case "D" -> DEALER;
            case "R" -> RECOVERY;
            case "R2" -> LATER_RECOVERY;
            case "C" -> PAYER;
            case "X" -> OTHER;
            case "outsider" -> OUTSIDER;
            default -> throw new IllegalArgumentException(role);
        };
    }

    static Candidate candidate(String name, JsonObject e, int height) {
        String reference = e.get("reference").getAsString();
        String action = reference.equals("refundUsingHoldTxId") ? "refund" : reference;
        // A reference derived from the hold transaction instead of the deposit names another order.
        String id = reference.equals("refundUsingHoldTxId") ? ORDER.id().replace(DEPOSIT.id(), digest("hold")) : ORDER.id();
        String from = key(e.get("signer").getAsString());
        Network n = e.has("asset") ? Network.valueOf(e.get("asset").getAsString()) : FCH;
        var tx = new Spend(List.of(from), List.of(new Output(e.get("amount").getAsLong(), script(key(e.get("to").getAsString()))),
                new Output(0, referenceScript(digest("MySwap/1|" + id + "|" + action))), new Output(100, script(from))), 294);
        long depth = e.has("confirmed") && !e.get("confirmed").getAsBoolean() ? 1 : 6;
        return new Candidate(at(n, height, 2, name), depth, tx);
    }

    @Test void recoveryVectorsMatchTheAuditOrAreListed() throws Exception {
        JsonObject file = JsonParser.parseString(Files.readString(Path.of("examples/recovery-vectors.json"))).getAsJsonObject();
        JsonObject order = file.getAsJsonObject("order");
        assertEquals(ORDER.amount(), order.get("amount").getAsLong());
        assertEquals(TERMS.side(FCH).refundFee(), order.get("refundFee").getAsLong());
        JsonObject events = file.getAsJsonObject("events");
        Set<String> skipped = new TreeSet<>();
        int checked = 0;
        for (JsonElement element : file.getAsJsonArray("cases")) {
            JsonObject c = element.getAsJsonObject();
            Optional<String> outside = NOT_AUDIT.keySet().stream().filter(c::has).findFirst();
            if (outside.isPresent()) { skipped.add(outside.get()); continue; }
            // Repeated names are repeated scans of the same transaction.
            Map<String,Candidate> seen = new HashMap<>();
            List<Candidate> observed = new ArrayList<>();
            int height = 107;
            for (JsonElement name : c.getAsJsonArray("observed")) {
                String label = name.getAsString();
                int h = height++;
                observed.add(seen.computeIfAbsent(label, l -> candidate(l, events.getAsJsonObject(l), h)));
            }
            String actual;
            try {
                actual = switch (evaluate(ORDER, 4, observed).status()) {
                    case "REFUND_OBSERVED" -> "refunded";
                    case "REFUND_CONFIRMING" -> "refundConfirming";
                    case "IN_RECOVERY" -> "inRecovery";
                    case "PAYOUT_OBSERVED" -> "paid";
                    default -> throw new AssertionError(c.toString());
                };
            } catch (Missing e) {
                actual = "unverified";
            } catch (Conflict e) {
                actual = "disputed";
            }
            assertEquals(c.get("status").getAsString(), actual, c.toString());
            checked++;
        }
        assertEquals(new TreeSet<>(NOT_AUDIT.keySet()), skipped);
        assertEquals(15, checked);
    }
}
