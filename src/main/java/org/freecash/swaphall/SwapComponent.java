package org.freecash.swaphall;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import fapi.FapiCode;
import fapi.FapiComponent;
import fapi.message.FapiRequest;
import fapi.message.FapiResponse;
import fapi.service.FapiServer;

import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.function.BooleanSupplier;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.freecash.swaphall.Model.*;

/**
 * The hall as a FAPI component, SWAP_HALL@No1_NrC7. Wallets reach it with the FAPI clients they have:
 * {@code swap_hall.health}, {@code swap_hall.dealers} and {@code swap_hall.payment} for everyone and free, so a
 * customer can check their own payment without a balance; {@code swap_hall.history} for everyone at the
 * hall's price; {@code swap_hall.status} and
 * {@code swap_hall.deliver} for the hall's registered dealers only, free. The reads are the same as the
 * HTTP API's; a delivery goes through the same check as the HTTP relay.
 */
final class SwapComponent implements FapiComponent {
    static final String TYPE = "SWAP_HALL@No1_NrC7";
    static final Set<String> FREE = Set.of("swap_hall.health", "swap_hall.dealers", "swap_hall.payment", "swap_hall.status", "swap_hall.deliver");
    /** The free reads anyone may make, rate-limited because nothing pays for them (FBSP2V4). */
    static final Set<String> LIMITED = Set.of("swap_hall.health", "swap_hall.dealers", "swap_hall.payment");
    static final int PER_PEER_PER_MINUTE = 60, ALL_PER_MINUTE = 600;

    private final HallHttp reads;
    private final FudpDelivery.Handler deliver;
    private final BooleanSupplier serving;
    private final Map<String, String> dealers = new HashMap<>();
    private String hallFid;
    private final java.util.function.LongSupplier millis;
    private long minute = -1;
    private int all;
    private final Map<String, Integer> perPeer = new HashMap<>();

    SwapComponent(Config config, HallHttp reads, FudpDelivery.Handler deliver, BooleanSupplier serving) {
        this(config, reads, deliver, serving, System::currentTimeMillis);
    }

    SwapComponent(Config config, HallHttp reads, FudpDelivery.Handler deliver, BooleanSupplier serving,
                  java.util.function.LongSupplier millis) {
        this.millis = millis;
        this.reads = reads;
        this.deliver = deliver;
        this.serving = serving;
        for (Dealer d : config.dealers()) require(dealers.put(d.fch().dealer(), d.sid()) == null, "Duplicate dealer FID");
    }

    @Override public String getName() { return "SWAP_HALL"; }

    @Override public List<String> getApiList() {
        return List.of("swap_hall.health", "swap_hall.dealers", "swap_hall.payment", "swap_hall.history", "swap_hall.status", "swap_hall.deliver");
    }

    @Override public void initialize(FapiServer server) {
        hallFid = server.getFudpNode() == null ? null : server.getFudpNode().getLocalFid();
    }

    @Override public boolean isFree(String api, String peerId) { return FREE.contains(api); }

    @Override public FapiResponse handleRequest(FapiRequest request, String peerId) {
        String id = request.getId();
        if (LIMITED.contains(request.getApi()) && !admit(peerId))
            return FapiResponse.error(id, FapiCode.TOO_MANY_REQUESTS, "Busy: try again in a minute");
        try {
            JsonObject p = params(request);
            HallHttp.Response r = switch (request.getApi()) {
                case "swap_hall.health" -> reads.answer("/health", null);
                case "swap_hall.dealers" -> reads.answer("/dealers", null);
                case "swap_hall.payment" -> {
                    String network = text(p, "network"), txid = text(p, "txid");
                    require(network.matches("FCH|BCH") && txid.matches("[0-9a-f]{64}"), "Invalid payment");
                    yield reads.answer("/payments/" + network + "/" + txid, null);
                }
                case "swap_hall.history" -> {
                    String sid = text(p, "sid");
                    require(sid.matches("[0-9a-f]{64}"), "Invalid dealer");
                    StringBuilder q = new StringBuilder();
                    for (String k : new String[]{"after", "limit"}) {
                        if (!p.has(k)) continue;
                        String v = p.get(k).getAsString();
                        require(v.matches("[0-9]{1,19}"), "Invalid page");
                        q.append(q.length() == 0 ? "" : "&").append(k).append('=').append(v);
                    }
                    yield reads.answer("/dealers/" + sid + "/history", q.length() == 0 ? null : q.toString());
                }
                case "swap_hall.status" -> {
                    String sid = dealers.get(peerId);
                    yield sid == null ? new HallHttp.Response(403, Map.of("error", "Not a dealer of this hall"))
                            : new HallHttp.Response(200, Map.of("sid", sid, "dealer", peerId,
                                    "hall", String.valueOf(hallFid), "serving", serving.getAsBoolean()));
                }
                case "swap_hall.deliver" -> {
                    String sid = dealers.get(peerId);
                    yield sid == null ? new HallHttp.Response(403, Map.of("error", "Not a dealer of this hall"))
                            : deliver.deliver(sid, JSON.toJson(p).getBytes(UTF_8));
                }
                default -> new HallHttp.Response(404, Map.of("error", "Unknown operation"));
            };
            return response(id, r);
        } catch (NoSuchElementException e) {
            return FapiResponse.error(id, FapiCode.NOT_FOUND, "Unknown dealer");
        } catch (IllegalArgumentException | JsonParseException | IllegalStateException e) {
            return FapiResponse.error(id, e instanceof IllegalStateException ? FapiCode.SERVICE_UNAVAILABLE : FapiCode.BAD_REQUEST,
                    e instanceof IllegalStateException ? "Observation unavailable" : "Invalid request");
        } catch (SQLException e) {
            return FapiResponse.error(id, FapiCode.SERVICE_UNAVAILABLE, "Observation unavailable");
        } catch (Exception e) {
            return FapiResponse.error(id, FapiCode.INTERNAL_ERROR, "Request failed");
        }
    }

    /** One free read for this peer in the current minute, within its own and the hall's budget. */
    private synchronized boolean admit(String peerId) {
        long now = millis.getAsLong() / 60_000;
        if (now != minute) { minute = now; all = 0; perPeer.clear(); }
        int mine = perPeer.getOrDefault(peerId, 0);
        if (mine >= PER_PEER_PER_MINUTE || all >= ALL_PER_MINUTE) return false;
        perPeer.put(peerId, mine + 1);
        all++;
        return true;
    }

    private static JsonObject params(FapiRequest request) {
        Object o = request.getParams();
        if (o == null) return new JsonObject();
        JsonElement e = JSON.toJsonTree(o);
        require(e.isJsonObject(), "Parameters must be an object");
        return e.getAsJsonObject();
    }

    private static String text(JsonObject p, String key) {
        require(p.has(key) && p.get(key).isJsonPrimitive(), "Missing " + key);
        return p.get(key).getAsString();
    }

    /** 200 is FAPI's success, with the body as data; any other code is an error with its message. */
    private static FapiResponse response(String id, HallHttp.Response r) {
        // As a JSON tree, so whole numbers stay whole: a plain Object would turn them into doubles.
        JsonElement body = JSON.toJsonTree(r.body());
        if (r.code() == 200) return FapiResponse.success(id, body);
        String message = body.isJsonObject() && body.getAsJsonObject().has("error")
                ? body.getAsJsonObject().get("error").getAsString() : "Error " + r.code();
        return FapiResponse.error(id, r.code(), message);
    }
}
