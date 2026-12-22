package org.freecash.swaphall;

import com.google.gson.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.freecash.swaphall.Model.*;
import static org.junit.jupiter.api.Assertions.*;

class OrderingTest {
    @TempDir Path dir;

    @Test void reproduceAllTenFchBchScanExamplesFromMySwap() throws Exception {
        Config c = LedgerTest.config();
        Dealer dealer = c.dealers().get(0);
        var v = JsonParser.parseString(Files.readString(Path.of("examples/ordering-vectors.json"))).getAsJsonObject();
        JsonObject definitions = v.getAsJsonObject("events");
        int count = 0;
        for (JsonElement item : v.getAsJsonArray("cases")) {
            JsonObject example = item.getAsJsonObject();
            if (example.getAsJsonArray("tips").get(0).getAsJsonObject().has("Ethereum")) continue;
            String name = example.get("name").getAsString();
            String trial = example.has("status") ? example.get("status").getAsString() : "";
            Map<String,String> names = new HashMap<>();
            example.getAsJsonArray("events").forEach(e -> names.put(digest(e.getAsString()),e.getAsString()));
            try (Ledger db = new Ledger(dir.resolve("case"+(++count)),c)) {
                long after = 0;
                List<List<String>> rounds = new ArrayList<>();
                for (JsonElement t : example.getAsJsonArray("tips")) {
                    JsonObject tips = t.getAsJsonObject();
                    Source a = source(dealer,Network.FCH,tips,definitions,names);
                    Source b = source(dealer,Network.BCH,tips,definitions,names);
                    if (trial.equals("incomplete")) b = (h,x)->{ throw new java.io.IOException("missing page"); };
                    if (trial.equals("forkOnLastScan") && !rounds.isEmpty()) a = (h,x)->{ throw new Fork(); };
                    Status status = new HallScanner(db,a,b).scan();
                    if (status.coverage()!=Coverage.COMPLETE) {
                        assertEquals(trial.equals("incomplete") ? Coverage.INCOMPLETE : Coverage.FORK,status.coverage(),name);
                        assertTrue(db.page(dealer.sid(),after,10,false).entries().isEmpty());
                        break;
                    }
                    Page page = db.page(dealer.sid(),after,10,false);
                    after = page.nextAfter();
                    rounds.add(page.entries().stream().map(e -> names.get(e.event().txid())).toList());
                }
                assertEquals(example.get("expectedRounds"),JSON.toJsonTree(rounds),name);
                if (example.has("publishedRounds")) assertNotEquals(example.get("publishedRounds"),JSON.toJsonTree(rounds));
            }
        }
        assertEquals(10,count);
    }

    private static Source source(Dealer dealer, Network network, JsonObject tips, JsonObject events,
                                  Map<String,String> names) {
        return (start,watches) -> {
            List<Frame> frames = new ArrayList<>();
            Head prev = start;
            for (long height = start.height()+1; height<=tips.get(network.name()).getAsLong(); height++) {
                Head h = new Head(height,digest(network+"-"+height));
                List<Movement> movements = new ArrayList<>();
                long time = 1000;
                for (var label : names.entrySet()) {
                    JsonArray row = events.getAsJsonArray(label.getValue());
                    if (!row.get(0).getAsString().equals(network.name())) continue;
                    long included = row.get(1).getAsLong();
                    if (height == included+1) time = 1000 + row.get(4).getAsLong();
                    if (height == included) {
                        Side side = dealer.side(network);
                        String address = row.get(5).getAsString().equals("swap") ? side.dealer() : side.vault();
                        movements.add(new Movement(label.getKey(),row.get(2).getAsInt(),List.of(),
                                List.of(new Leg(row.get(3).getAsInt(),address,50000))));
                    }
                }
                frames.add(new Frame(h,prev.hash(),time,movements));
                prev = h;
            }
            return new Window(start,prev,frames);
        };
    }
}
