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
import java.util.LinkedHashMap;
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
    static final Set<String> FREE = Set.of("swap_hall.pairs", "swap_hall.health", "swap_hall.dealers", "swap_hall.payment", "swap_hall.fees", "swap_hall.status", "swap_hall.deliver");
    /** The free reads anyone may make, rate-limited because nothing pays for them (FBSP2V4). */
    static final Set<String> LIMITED = Set.of("swap_hall.pairs", "swap_hall.health", "swap_hall.dealers", "swap_hall.payment", "swap_hall.fees");
    static final int PER_PEER_PER_MINUTE = 60, ALL_PER_MINUTE = 600;

    /** One pair the hall serves, with its own ledger behind {@code reads}. */
    record Pair(Config config, HallHttp reads, FudpDelivery.Handler deliver, BooleanSupplier serving) {}
    private record Registered(String sid, Pair pair) {}

    /** What a call without a pair means, as in FBSP2V4, when the hall serves it. */
    static final String DEFAULT_PAIR = "FCH/BCH";
    private final Map<String, Pair> pairs = new LinkedHashMap<>();
    private final Map<String, Registered> dealers = new HashMap<>();
    private final Map<String, Pair> bySid = new HashMap<>();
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
        this(List.of(new Pair(config, reads, deliver, serving)), millis);
    }

    SwapComponent(List<Pair> served, java.util.function.LongSupplier millis) {
        this.millis = millis;
        require(!served.isEmpty(), "No pair to serve");
        for (Pair p : served) {
            require(pairs.put(p.config().pair(), p) == null, "Duplicate pair");
            for (Dealer d : p.config().dealers()) {
                require(dealers.put(d.fch().dealer(), new Registered(d.sid(), p)) == null, "Duplicate dealer FID");
                require(bySid.put(d.sid(), p) == null, "Duplicate dealer");
            }
        }
    }

    /** The pair a call names. Without one: the only pair whose other coin is {@code network}, else FCH/BCH, else the first. */
    private Pair pair(JsonObject p, String network) {
        if (p.has("pair")) {
            Pair named = pairs.get(text(p, "pair"));
            require(named != null, "Pair not served");
            return named;
        }
        if (network != null && !network.equals("FCH")) {
            Pair only = pairs.get("FCH/" + network);
            require(only != null, "Pair not served");
            return only;
        }
        return pairs.getOrDefault(DEFAULT_PAIR, pairs.values().iterator().next());
    }

    @Override public String getName() { return "SWAP_HALL"; }

    @Override public List<String> getApiList() {
        return List.of("swap_hall.pairs", "swap_hall.health", "swap_hall.dealers", "swap_hall.payment", "swap_hall.history", "swap_hall.fees", "swap_hall.status", "swap_hall.deliver");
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
                case "swap_hall.pairs" -> {
                    boolean all = all(p);
                    var list = new java.util.ArrayList<Map<String, Object>>();
                    for (var e : pairs.entrySet()) {
                        var late = e.getValue().reads().overdue();
                        var row = new LinkedHashMap<String, Object>();
                        row.put("pair", e.getKey());
                        row.put("serving", e.getValue().serving().getAsBoolean());
                        row.put("dealers", e.getValue().config().dealers().stream().map(Dealer::sid).filter(x -> all || !late.contains(x)).toList());
                        if (all && !late.isEmpty()) row.put("feeOverdue", late.stream().sorted().toList());
                        list.add(row);
                    }
                    yield new HallHttp.Response(200, Map.of("pairs", list));
                }
                case "swap_hall.health" -> pair(p, null).reads().answer("/health", null);
                case "swap_hall.dealers" -> pair(p, null).reads().answer("/dealers", all(p) ? "all=true" : null);
                case "swap_hall.payment" -> {
                    String network = text(p, "network"), txid = text(p, "txid");
                    require(network.matches("FCH|BCH|DOGE") && txid.matches("[0-9a-f]{64}"), "Invalid payment");
                    yield pair(p, network).reads().answer("/payments/" + network + "/" + txid, null);
                }
                case "swap_hall.fees" -> {
                    String sid = text(p, "sid");
                    require(sid.matches("[0-9a-f]{64}"), "Invalid dealer");
                    yield bySid.getOrDefault(sid, pairs.values().iterator().next()).reads().answer("/dealers/" + sid + "/fees", null);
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
                    // A dealer of no pair here is unknown, whichever ledger is asked.
                    yield bySid.getOrDefault(sid, pairs.values().iterator().next()).reads().answer("/dealers/" + sid + "/history", q.length() == 0 ? null : q.toString());
                }
                case "swap_hall.status" -> {
                    Registered d = dealers.get(peerId);
                    yield d == null ? new HallHttp.Response(403, Map.of("error", "Not a dealer of this hall"))
                            : new HallHttp.Response(200, Map.of("sid", d.sid(), "dealer", peerId, "pair", d.pair().config().pair(),
                                    "hall", String.valueOf(hallFid), "serving", d.pair().serving().getAsBoolean()));
                }
                case "swap_hall.deliver" -> {
                    Registered d = dealers.get(peerId);
                    yield d == null ? new HallHttp.Response(403, Map.of("error", "Not a dealer of this hall"))
                            : d.pair().deliver().deliver(d.sid(), JSON.toJson(p).getBytes(UTF_8));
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
        // A registered dealer watches through these calls: strangers must not use up its share.
        boolean stranger = !dealers.containsKey(peerId);
        if (mine >= PER_PEER_PER_MINUTE || stranger && all >= ALL_PER_MINUTE) return false;
        perPeer.put(peerId, mine + 1);
        if (stranger) all++;
        return true;
    }

    private static JsonObject params(FapiRequest request) {
        Object o = request.getParams();
        if (o == null) return new JsonObject();
        JsonElement e = JSON.toJsonTree(o);
        require(e.isJsonObject(), "Parameters must be an object");
        return e.getAsJsonObject();
    }

    /** Whether dealers with an overdue hall fee are asked for too. */
    private static boolean all(JsonObject p) {
        if (!p.has("all")) return false;
        String v = text(p, "all");
        require(v.equals("true") || v.equals("false"), "Invalid all");
        return v.equals("true");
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
