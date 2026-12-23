package org.freecash.swaphall;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.util.*;

import static org.freecash.swaphall.Model.*;
import static org.freecash.swaphall.AuditArchive.*;
import static org.freecash.swaphall.EvidenceAudit.*;
import static org.freecash.swaphall.SignedSpend.*;

/**
 * After a lost dealer phone's final sweep: the old dealer key's credits and spends, read from two
 * independently pinned captures of each chain, as MySwap's rebuild verifier reads them
 * (integration/reconcile/rebuild.py). Every transaction in the range must be present, so none can
 * hide a spend. Read-only: no wallet, signing or relay.
 *
 * <p>The vault balances and the fees payable come from the owner's settings: this view does not
 * scan the vault, and the rebuild verifier bounds the fees by what the settled payouts earned.
 */
final class ChainView {
    record Settings(String sid, String dealerKey, Range fch, Range bch, Map<String,String> sweep,
                    Map<String,Long> vault, Map<String,Long> fees, Integer swapBps, Integer hallBps) {
        Settings {
            need(hex(sid) && dealerKey != null && dealerKey.matches("0[23][0-9a-f]{64}") && sweep != null
                    && vault != null && fees != null && swapBps != null && hallBps != null,
                    "Missing chain view settings");
        }
    }

    static final Map<Network,Integer> DEPTH = Map.of(Network.FCH, 30, Network.BCH, 10);

    static JsonObject build(Settings s, Chain fch, Chain bch) {
        JsonObject view = new JsonObject();
        view.addProperty("dealerSid", s.sid());
        JsonObject depth = new JsonObject(), vault = new JsonObject(), sweep = new JsonObject();
        for (Network n : List.of(Network.FCH, Network.BCH)) {
            depth.addProperty(n.name(), DEPTH.get(n));
            Long v = s.vault().get(n.name());
            String sw = s.sweep().get(n.name());
            need(v != null && v >= 0 && hex(sw), "Missing vault or sweep for " + n);
            vault.addProperty(n.name(), v);
            sweep.addProperty(n.name(), sw);
        }
        view.add("depth", depth);
        view.add("vault", vault);
        view.add("sweep", sweep);
        JsonArray credits = new JsonArray(), transfers = new JsonArray();
        for (Chain chain : List.of(fch, bch)) collect(s, chain, credits, transfers);
        view.add("credits", credits);
        view.add("transfers", transfers);
        JsonObject fees = new JsonObject();
        for (String k : List.of("fchOwner", "fchHall", "bchOwner", "bchHall")) {
            Long v = s.fees().get(k);
            need(v != null && v >= 0, "Missing fees payable");
            fees.addProperty(k, v);
        }
        view.add("fees", fees);
        return view;
    }

    private static void collect(Settings s, Chain chain, JsonArray credits, JsonArray transfers) {
        String script = SignedSpend.script(s.dealerKey());
        byte[] key = HexFormat.of().parseHex(s.dealerKey());
        for (At at : chain.positions()) {
            if (at.position() == 0) continue;   // the block reward pays no dealer and spends no coin
            var tx = SignedSpend.decode(at.id(), chain.raw().get(at.id()));
            boolean spends = false;
            for (var in : tx.getInputs()) spends |= signedBy(in.getScriptBytes(), key);
            if (spends) {
                Spend spend = SignedSpend.verify(tx, chain.raw());
                JsonObject t = new JsonObject();
                t.addProperty("txid", at.id());
                t.addProperty("asset", chain.network().name());
                t.addProperty("confirmations", chain.depth(at));
                JsonArray inputs = new JsonArray();
                for (var in : tx.getInputs())
                    inputs.add(in.getOutpoint().getHash() + ":" + in.getOutpoint().getIndex());
                t.add("inputs", inputs);
                JsonArray outputs = new JsonArray();
                for (Output o : spend.outputs()) {
                    JsonObject out = new JsonObject();
                    out.addProperty("amount", o.amount());
                    out.addProperty("script", o.script());
                    outputs.add(out);
                }
                t.add("outputs", outputs);
                transfers.add(t);
                continue;
            }
            List<Output> outputs = SignedSpend.outputs(tx);
            for (int i = 0; i < outputs.size(); i++) {
                if (!outputs.get(i).script().equals(script) || outputs.get(i).amount() <= 0) continue;
                JsonObject c = new JsonObject();
                c.addProperty("credit", chain.network() + "|" + at.id() + "|" + i);
                c.addProperty("amount", outputs.get(i).amount());
                c.addProperty("confirmations", chain.depth(at));
                c.addProperty("swapBps", s.swapBps());
                c.addProperty("hallBps", s.hallBps());
                credits.add(c);
            }
        }
    }

    /** An input whose unlocking script ends with a push of this compressed public key. */
    private static boolean signedBy(byte[] unlock, byte[] key) {
        int n = unlock.length;
        if (n < 34 || unlock[n - 34] != 33) return false;
        return Arrays.equals(Arrays.copyOfRange(unlock, n - 33, n), key);
    }

    static void run(String[] args) throws Exception {
        Settings s = read(Path.of(args[1]), Settings.class);
        Capture a = read(Path.of(args[2]), Capture.class), b = read(Path.of(args[3]), Capture.class);
        JsonObject view = build(s, compare(Network.FCH, s.fch(), a.fch(), b.fch()),
                compare(Network.BCH, s.bch(), a.bch(), b.bch()));
        System.out.println(new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(view));
    }
}
