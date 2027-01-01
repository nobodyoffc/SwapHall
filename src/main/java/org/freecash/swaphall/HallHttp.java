package org.freecash.swaphall;

import com.google.gson.*;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.freecash.swaphall.Model.*;

/** Loopback-only observation API. No signing, dealer uploads, raw transaction intake or relay. */
public final class HallHttp implements AutoCloseable {
    private final Ledger ledger;
    private final java.util.function.Supplier<Monitor.Health> monitor;
    private final HttpServer server;
    private final Map<String,byte[]> tokens = new HashMap<>();
    private final ExecutorService workers = new ThreadPoolExecutor(2,4,30,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32),new ThreadPoolExecutor.CallerRunsPolicy());
    private final Set<String> hints = new HashSet<>();
    private final Clock clock;
    private long minute;
    private int requests;

    public HallHttp(Ledger ledger, int port, Map<String,String> dealerTokens) throws IOException {
        this(ledger,port,dealerTokens,Clock.systemUTC());
    }
    HallHttp(Ledger ledger, int port, Map<String,String> dealerTokens, Clock clock) throws IOException {
        this(ledger,port,dealerTokens,clock,null);
    }
    HallHttp(Ledger ledger,int port,Map<String,String> dealerTokens,Clock clock,
             java.util.function.Supplier<Monitor.Health> monitor) throws IOException {
        this.monitor=monitor;
        this.ledger = ledger;
        this.clock = clock;
        Set<String> used = new HashSet<>();
        dealerTokens.forEach((sid,token) -> {
            ledger.config().dealer(sid);
            require(token.matches("[a-zA-Z0-9._~-]{32,256}") && used.add(token),"Invalid dealer token");
            tokens.put(sid,("Bearer " + token).getBytes(UTF_8));
        });
        server = HttpServer.create(new InetSocketAddress("127.0.0.1",port),32);
        server.createContext("/",this::handle);
        server.setExecutor(workers);
    }
    private FeeBook fees;
    /** The dealers' fee debts: overdue ones leave the lists, and fee payments are relayed. */
    void withFees(FeeBook book) { fees=book; }
    Set<String> overdue() { return fees==null?Set.of():fees.overdue(); }

    private java.util.function.Supplier<Object> money;
    /** The hall's own payments, for the operator on the server only. */
    void withMoney(java.util.function.Supplier<Object> status) { money=status; }

    private Relay.Broadcaster relay;
    private java.nio.file.Path relayLog;

    /** Accept dealer settlements on POST /dealer/deliveries and relay those that settle a known order. */
    void enableRelay(Relay.Broadcaster broadcaster, java.nio.file.Path log) {
        relay=broadcaster;
        relayLog=log;
    }

    /** The reads wallets get through the SWAP_HALL component: no diagnostics, order feed, hints or deliveries. */
    static boolean publicPath(String path) {
        return path.equals("/health") || path.equals("/dealers") || path.matches("/dealers/[0-9a-f]{64}/history")
                || path.matches("/payments/(FCH|BCH|DOGE)/[0-9a-f]{64}|/dealers/[0-9a-f]{64}/fees");
    }

    public int port() { return server.getAddress().getPort(); }
    public void start() { server.start(); }

    record Response(int code, Object body) {}
    private static Response ok(Object body) { return new Response(200,body); }
    private static Response error(int code,String message) { return new Response(code,Map.of("error",message)); }

    private void handle(HttpExchange req) throws IOException {
        try (req) {
            Response res;
            try {
                res = loopbackHost(req) ? route(req) : error(421,"Unexpected host");
            } catch (NoSuchElementException e) {
                res = error(404,"Unknown dealer");
            } catch (IllegalArgumentException | JsonParseException e) {
                res = error(400,"Invalid request");
            } catch (IllegalStateException | SQLException e) {
                res = error(503,"Observation unavailable");
            } catch (RuntimeException e) {
                res = error(500,"Request failed");
            }
            byte[] bytes = JSON.toJson(res.body()).getBytes(UTF_8);
            req.getResponseHeaders().set("Content-Type","application/json; charset=utf-8");
            req.getResponseHeaders().set("Cache-Control","no-store");
            req.sendResponseHeaders(res.code(),bytes.length);
            req.getResponseBody().write(bytes);
        }
    }

    // Called under the ledger lock so metadata and rows always describe the same cutoffs.
    private Response observation(Status status, Object body) {
        JsonObject json = JSON.toJsonTree(body).getAsJsonObject();
        json.addProperty("protocol","SwapHall/observation/1");
        json.addProperty("hallId",ledger.config().hallId());
        json.addProperty("mode",ledger.isReplay() || monitor!=null ? "HISTORICAL" : "CAPTURE");
        if (monitor!=null) json.addProperty("continuous",true);
        json.addProperty("snapshotId",ledger.snapshotId(status));
        return ok(json);
    }

    private Response route(HttpExchange req) throws IOException, SQLException {
        String path = req.getRequestURI().getRawPath();
        String method = req.getRequestMethod();
        if (monitor!=null) {
            if (relay!=null && "/dealer/deliveries".equals(path)) return deliver(req,method);
            if (!"GET".equals(method)) return error(405,"Read-only monitoring");
            if ("/monitor".equals(path)) {
                var body=JSON.toJsonTree(monitor.get()).getAsJsonObject();
                body.addProperty("diagnosticsVersion",2);
                return ok(body);
            }
            if ("/payments".equals(path)) return money==null?error(404,"The hall's own payments are off"):ok(money.get());
            if (ledger==null) return "/health".equals(path)?ok(monitor.get()):error(404,"No watch configured");
            synchronized (ledger) {
                if (!monitor.get().serving()) return "/health".equals(path)
                        ? new Response(503,monitor.get()) : error(503,"Waiting for both monitored chains");
                return read(req,path,method,req.getRequestURI().getRawQuery());
            }
        }
        return read(req,path,method,req.getRequestURI().getRawQuery());
    }

    /**
     * A wallet read for the hall's SWAP component, answered as GET {@code path?query} would be on
     * this API, monitor checks included: only the paths {@link #publicPath} names, so no order feed.
     */
    Response answer(String path, String query) throws IOException, SQLException {
        if (!publicPath(path)) return error(404,"Unknown operation");
        if (monitor!=null) {
            if (ledger==null) return "/health".equals(path)?ok(monitor.get()):error(404,"No watch configured");
            synchronized (ledger) {
                if (!monitor.get().serving()) return "/health".equals(path)
                        ? new Response(503,monitor.get()) : error(503,"Waiting for both monitored chains");
                return read(null,path,"GET",query);
            }
        }
        return read(null,path,"GET",query);
    }

    private Response read(HttpExchange req,String path,String method,String query) throws IOException,SQLException {
        if (ledger.isReplay() && !"GET".equals(method)) return error(405,"Read-only replay");
        if ("/dealer/deliveries".equals(path)) return error(501,"Relay disabled");
        if ("/payments/notify".equals(path)) {
            if (!"POST".equals(method)) return error(405,"POST required");
            return notifyPayment(req);
        }
        if (!"GET".equals(method)) return error(405,"GET required");
        if ("/health".equals(path)) {
            Status status = ledger.status();
            return observation(status,status);
        }
        if ("/dealers".equals(path)) {
            synchronized (ledger) {
                Status status = ledger.status();
                require(query==null || query.equals("all=true"),"Invalid parameter");
                var late=overdue();
                var list=new JsonArray();
                for (Listing l:ledger.listings()) {
                    boolean out=late.contains(l.service().sid());
                    if (out && query==null) continue;
                    var row=JSON.toJsonTree(l).getAsJsonObject();
                    if (out) row.addProperty("feeOverdue",true);
                    list.add(row);
                }
                return observation(status,Map.of("status",status,"dealers",list));
            }
        }
        if (path.matches("/dealers/[0-9a-f]{64}/fees")) {
            if (fees==null) return error(503,"Fees not computed");
            synchronized (ledger) {
                Status status=ledger.status();
                var body=fees.fees(path.split("/")[2]);
                if (body==null) return error(404,"Unknown dealer");
                body.put("status",status);
                return observation(status,body);
            }
        }
        if (path.matches("/payments/(FCH|BCH|DOGE)/[0-9a-f]{64}")) {
            String[] parts = path.split("/");
            synchronized (ledger) {
                Status status = ledger.status();
                return observation(status,Map.of("status",status,"credits",
                        ledger.payments(Network.valueOf(parts[2]),parts[3])));
            }
        }
        boolean feed = "/dealer/orders".equals(path);
        if (feed || path.matches("/dealers/[0-9a-f]{64}/history")) {
            String sid = feed ? (req == null ? null : authenticate(req)) : path.split("/")[2];
            if (sid == null) return error(401,"Dealer authorization required");
            Map<String,String> params = new HashMap<>();
            if (query != null) for (String part : query.split("&",-1)) {
                require(part.matches("(after|limit)=[0-9]{1,19}"),"Invalid page");
                String[] pair = part.split("=");
                require(params.put(pair[0],pair[1]) == null,"Repeated parameter");
            }
            long after = Long.parseLong(params.getOrDefault("after","0"));
            int limit = Integer.parseInt(params.getOrDefault("limit","50"));
            synchronized (ledger) {
                Page page = ledger.page(sid,after,limit,feed);
                JsonObject json = JSON.toJsonTree(page).getAsJsonObject();
                json.addProperty("dealerSid",sid);
                json.addProperty("after",after);
                json.addProperty("total",ledger.count(sid,feed));
                json.addProperty("ordersOnly",feed);
                return observation(page.status(),json);
            }
        }
        return error(404,"Unknown operation");
    }

    private Response deliver(HttpExchange req,String method) throws IOException, SQLException {
        if (!"POST".equals(method)) return error(405,"POST required");
        String sid=authenticate(req);
        if (sid==null) return error(401,"Dealer authorization required");
        return deliverFrom(sid,req.getRequestBody().readNBytes(MAX_DELIVERY+1));
    }

    static final int MAX_DELIVERY=410_000;

    /**
     * The one delivery check, for a dealer already authenticated (by its token over HTTP,
     * or by its own key over FUDP): the settlement must match a known order of that dealer.
     */
    Response deliverFrom(String sid,byte[] body) throws SQLException {
        if (relay==null) return error(501,"Relay disabled");
        if (body.length>MAX_DELIVERY) return error(413,"Delivery too large");
        Relay.Request r;
        try {
            JsonElement message=JsonParser.parseString(new String(body,UTF_8));
            require(message.isJsonObject(),"Expected JSON");
            if (FeeRelay.names(message.getAsJsonObject())) return deliverFee(sid,FeeRelay.parse(message.getAsJsonObject()));
            r=Relay.parse(message.getAsJsonObject());
        } catch (RuntimeException e) {
            return error(400,"Invalid delivery");
        }
        Event order;
        boolean renamed=false;
        synchronized (ledger) {
            if (!monitor.get().serving()) return error(503,"Waiting for both monitored chains");
            order=ledger.order(sid,r.order());
            if (order==null && r.deposit()!=null) {
                try { order=ledger.renamedOrder(sid,r.order(),HexFormat.of().parseHex(r.deposit())); }
                catch (IllegalArgumentException e) { return error(422,e.getMessage()); }
                renamed=order!=null;
            }
        }
        if (order==null) return error(404,"Unknown order");
        try {
            var record=Relay.relay(ledger.config(),order,r,relay,relayLog);
            if (renamed) remember(order);
            return new Response(Boolean.TRUE.equals(record.get("relayed"))?200:502,record);
        } catch (IllegalArgumentException e) {
            return error(422,e.getMessage());
        } catch (Exception e) {
            return error(500,"Relay failed");
        }
    }

    /** The fee book counts this swap by the ID its payment was first mined under. Its failure is no reason to hold a payout. */
    private void remember(Event order) {
        if (fees==null) return;
        try {
            for (Event e:ledger.deposits()) if (e.sid().equals(order.sid()) && e.network()==order.network() && e.block().equals(order.block())
                    && e.position()==order.position() && e.output()==order.output()) fees.renamed(e.id(),order.txid());
        } catch (SQLException | RuntimeException e) { System.err.println("A renamed payment's fee is not counted yet ("+e.getClass().getSimpleName()+")"); }
    }

    private Response deliverFee(String sid,FeeRelay.Request r) {
        if (fees==null || !monitor.get().serving()) return error(503,"Waiting for both monitored chains");
        try {
            var record=FeeRelay.relay(fees,sid,r,relay,relayLog);
            return new Response(Boolean.TRUE.equals(record.get("relayed"))?200:502,record);
        } catch (FeeRelay.Later e) {
            return error(503,e.getMessage());
        } catch (IllegalArgumentException | EvidenceAudit.Conflict | EvidenceAudit.Missing | ArithmeticException e) {
            return error(422,e.getMessage());
        } catch (Exception e) {
            return error(500,"Relay failed");
        }
    }

    // A browser page that rebinds its own domain to 127.0.0.1 still sends that domain as Host.
    private boolean loopbackHost(HttpExchange req) {
        List<String> values = req.getRequestHeaders().get("Host");
        if (values == null || values.size() != 1) return false;
        String host = values.get(0).toLowerCase(Locale.ROOT);
        return host.equals("127.0.0.1:" + port()) || host.equals("localhost:" + port());
    }

    private String authenticate(HttpExchange req) {
        List<String> values = req.getRequestHeaders().get("Authorization");
        if (values == null || values.size()!=1) return null;
        byte[] supplied = values.get(0).getBytes(UTF_8);
        for (var e : tokens.entrySet()) if (MessageDigest.isEqual(e.getValue(),supplied)) return e.getKey();
        return null;
    }

    // Fixed-size, short-lived receipt cache. A hint never starts, splits or advances a scan.
    private Response notifyPayment(HttpExchange req) throws IOException {
        synchronized (hints) {
            long now = clock.millis()/60_000;
            if (minute != now) { minute=now; requests=0; hints.clear(); }
            if (++requests > 60) return error(429,"Hint limit reached");
        }
        byte[] body = req.getRequestBody().readNBytes(513);
        if (body.length > 512) return error(413,"Hint too large");
        JsonElement message = JsonParser.parseString(new String(body,UTF_8));
        require(message.isJsonObject(),"Expected JSON");
        JsonObject json = message.getAsJsonObject();
        require(json.keySet().equals(Set.of("network","txid")),"Unexpected fields");
        for (String key : json.keySet())
            require(json.get(key).isJsonPrimitive() && json.getAsJsonPrimitive(key).isString(),"Expected strings");
        Network network = Network.valueOf(json.get("network").getAsString());
        String id = json.get("txid").getAsString();
        require(hex(id),"Invalid ID");
        synchronized (hints) {
            return new Response(202,Map.of("received",true,"duplicate",!hints.add(network+"|"+id)));
        }
    }

    @Override public void close() {
        server.stop(0);
        workers.shutdownNow();
    }
}
