package org.freecash.swaphall;

import com.google.gson.*;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import static org.freecash.swaphall.BchCheck.*;
import static org.freecash.swaphall.Model.*;

/**
 * The hall's own pruned Bitcoin Cash Node, read over JSON-RPC on the loopback interface with the
 * node's cookie file. Read-only calls only. It answers three paths under {@link BchCheck#NODE}:
 * {@code tip}, {@code hash/HEIGHT} and {@code block/HEIGHT} (verbosity 3: every input carries the
 * coin it spends, so no transaction index is needed). A block outside the prune window, a node
 * that is starting or unreachable, and an oversized reply are outages: another provider may stand
 * in for that round. Any other RPC error stops the round.
 */
final class BchNode implements Get {
    static final String TIP=NODE+"tip";
    private static final int MAX_BYTES=64*1024*1024;
    private static final Set<String> METHODS=Set.of("getblockchaininfo","getblockhash","getblock");
    private static final HttpClient CLIENT=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final URI endpoint;
    private final Path cookie;
    private final int limit;
    int requests;
    String failureCode;
    private long id;

    BchNode(int port,Path cookie,int limit) {
        require(port>=1 && port<=65535 && cookie!=null && limit>0,"Invalid BCH node settings");
        endpoint=URI.create("http://127.0.0.1:"+port+"/");
        this.cookie=cookie;
        this.limit=limit;
    }

    /** From BCHN_RPC_COOKIE and the optional BCHN_RPC_PORT (default 8332); null when unset. */
    static BchNode fromEnvironment(int limit) {
        String path=System.getenv("BCHN_RPC_COOKIE");
        if (path==null || path.isBlank()) return null;
        String port=System.getenv("BCHN_RPC_PORT");
        return new BchNode(port==null || port.isBlank()?8332:Integer.parseInt(port.trim()),Path.of(path.trim()),limit);
    }

    @Override public JsonObject read(String url) throws Exception {
        failureCode=null;
        require(url.startsWith(NODE),"Not a BCH node path");
        String path=url.substring(NODE.length());
        if (path.equals("tip")) return call("getblockchaininfo").getAsJsonObject();
        var m=java.util.regex.Pattern.compile("(hash|block)/(0|[1-9][0-9]{0,8})").matcher(path);
        require(m.matches(),"Unknown BCH node path");
        long height=Long.parseLong(m.group(2));
        String hash=call("getblockhash",new JsonPrimitive(height)).getAsString();
        require(hex(hash),"Invalid BCH node block hash");
        if (m.group(1).equals("hash")) {
            var row=new JsonObject();
            row.addProperty("height",height);
            row.addProperty("hash",hash);
            return row;
        }
        return call("getblock",new JsonPrimitive(hash),new JsonPrimitive(3)).getAsJsonObject();
    }

    private JsonElement call(String method,JsonElement... params) throws Exception {
        require(METHODS.contains(method),"Unsupported BCH node call");
        require(requests<limit,"BCH node request budget reached");
        requests++;
        String auth;
        try { auth=Files.readString(cookie,StandardCharsets.UTF_8).trim(); }
        catch (IOException e) { failureCode="NODE_COOKIE_UNREADABLE"; throw new BchProviders.Unavailable(failureCode); }
        require(auth.indexOf(':')>0,"Invalid BCH node cookie");
        var body=new JsonObject();
        body.addProperty("jsonrpc","1.0");
        body.addProperty("id",++id);
        body.addProperty("method",method);
        var list=new JsonArray();
        for (var p:params) list.add(p);
        body.add("params",list);
        var request=HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(30))
                .header("Content-Type","application/json")
                .header("Authorization","Basic "+Base64.getEncoder().encodeToString(auth.getBytes(StandardCharsets.UTF_8)))
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
        HttpResponse<java.io.InputStream> response;
        try { response=CLIENT.send(request,HttpResponse.BodyHandlers.ofInputStream()); }
        catch (HttpTimeoutException e) { failureCode="REQUEST_TIMEOUT"; throw new BchProviders.Unavailable(failureCode); }
        catch (IOException e) { failureCode="NODE_UNREACHABLE"; throw new BchProviders.Unavailable(failureCode); }
        byte[] bytes;
        try (var input=response.body()) {
            bytes=input.readNBytes(MAX_BYTES+1);
        }
        if (bytes.length>MAX_BYTES) { failureCode="RESPONSE_TOO_LARGE"; throw new BchProviders.Unavailable(failureCode); }
        int status=response.statusCode();
        if (status==401 || status==403) { failureCode="NODE_AUTH_FAILED"; throw new IOException("BCH node refused the cookie"); }
        JsonObject reply;
        try { reply=JsonParser.parseString(new String(bytes,StandardCharsets.UTF_8)).getAsJsonObject(); }
        catch (RuntimeException e) { failureCode="HTTP_"+status; throw new IOException("Unreadable BCH node reply"); }
        var error=reply.get("error");
        if (error!=null && !error.isJsonNull()) {
            var e=error.getAsJsonObject();
            int code=e.has("code")?e.get("code").getAsInt():0;
            String message=e.has("message")?e.get("message").getAsString():"";
            // -28: warming up. A pruned block is reported with code -1 and this fixed message.
            if (code==-28) { failureCode="NODE_STARTING"; throw new BchProviders.Unavailable(failureCode); }
            if (message.contains("pruned data")) { failureCode="BLOCK_PRUNED"; throw new BchProviders.Unavailable(failureCode); }
            failureCode="NODE_RPC_ERROR";
            throw new IOException("BCH node RPC error "+code);
        }
        require(status==200 && reply.has("result") && !reply.get("result").isJsonNull(),"Missing BCH node result");
        return reply.get("result");
    }
}
