package org.freecash.swaphall;

import com.google.gson.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static org.freecash.swaphall.BchCheck.NODE;
import static org.freecash.swaphall.Model.digest;
import static org.junit.jupiter.api.Assertions.*;

class BchNodeTest {
    @TempDir Path dir;

    /** A fake BCHN JSON-RPC endpoint on the loopback interface. */
    private static HttpServer rpc(String cookie,List<String> methods) throws IOException {
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",exchange->{
            String expected="Basic "+Base64.getEncoder().encodeToString(cookie.getBytes(StandardCharsets.UTF_8));
            int status=200;
            JsonObject reply=new JsonObject();
            if (!"POST".equals(exchange.getRequestMethod())
                    || !expected.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                status=401;
                reply=null;
            } else {
                var call=JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(),
                        StandardCharsets.UTF_8)).getAsJsonObject();
                String method=call.get("method").getAsString();
                methods.add(method);
                var params=call.getAsJsonArray("params");
                reply.add("id",call.get("id"));
                JsonElement result=JsonNull.INSTANCE, error=JsonNull.INSTANCE;
                switch (method) {
                    case "getblockchaininfo" -> result=JsonParser.parseString(
                            "{'chain':'main','blocks':41,'bestblockhash':'"+digest("tip")+"','initialblockdownload':false}");
                    case "getblockhash" -> {
                        long h=params.get(0).getAsLong();
                        if (h==9) error=JsonParser.parseString("{'code':-28,'message':'Loading block index...'}");
                        else if (h==8) error=JsonParser.parseString("{'code':-8,'message':'Block height out of range'}");
                        else result=new JsonPrimitive(digest("block"+h));
                    }
                    case "getblock" -> {
                        assertEquals(3,params.get(1).getAsInt());
                        if (params.get(0).getAsString().equals(digest("block7")))
                            error=JsonParser.parseString("{'code':-1,'message':'Block not available (pruned data)'}");
                        else result=JsonParser.parseString("{'hash':'"+params.get(0).getAsString()+"','tx':[]}");
                    }
                    default -> error=JsonParser.parseString("{'code':-32601,'message':'Method not found'}");
                }
                if (!error.isJsonNull()) status=500;
                reply.add("result",result);
                reply.add("error",error);
            }
            byte[] body=reply==null?new byte[0]:reply.toString().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status,body.length==0?-1:body.length);
            if (body.length>0) exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }

    @Test void readsTipHashAndBlockWithTheCookieAndMapsOutages() throws Exception {
        Path cookie=dir.resolve(".cookie");
        Files.writeString(cookie,"__cookie__:secret\n");
        List<String> methods=new ArrayList<>();
        var server=rpc("__cookie__:secret",methods);
        try {
            int port=server.getAddress().getPort();
            var node=new BchNode(port,cookie,20);
            assertEquals(41,node.read(BchNode.TIP).get("blocks").getAsLong());
            var hash=node.read(NODE+"hash/41");
            assertEquals(41,hash.get("height").getAsLong());
            assertEquals(digest("block41"),hash.get("hash").getAsString());
            assertEquals(digest("block41"),node.read(NODE+"block/41").get("hash").getAsString());
            assertEquals(List.of("getblockchaininfo","getblockhash","getblockhash","getblock"),methods);
            // Outside the prune window and while starting: outages another provider may cover.
            assertThrows(BchProviders.Unavailable.class,()->node.read(NODE+"block/7"));
            assertEquals("BLOCK_PRUNED",node.failureCode);
            assertThrows(BchProviders.Unavailable.class,()->node.read(NODE+"hash/9"));
            assertEquals("NODE_STARTING",node.failureCode);
            // Any other RPC error stops the round and is not replaced.
            var other=assertThrows(IOException.class,()->node.read(NODE+"hash/8"));
            assertFalse(other instanceof BchProviders.Unavailable);
            assertFalse(other.getMessage().contains("secret"));
            assertThrows(IllegalArgumentException.class,()->node.read(NODE+"tx/abc"));
            assertThrows(IllegalArgumentException.class,()->node.read(NODE+"block/-1"));
            assertThrows(IllegalArgumentException.class,()->node.read("https://example.org/"));
            // A changed cookie is read again on the next call; a wrong one is refused.
            Files.writeString(cookie,"__cookie__:other");
            assertThrows(IOException.class,()->node.read(BchNode.TIP));
            assertEquals("NODE_AUTH_FAILED",node.failureCode);
            Files.delete(cookie);
            assertThrows(BchProviders.Unavailable.class,()->node.read(BchNode.TIP));
            // The per-round request budget.
            Files.writeString(cookie,"__cookie__:secret");
            var small=new BchNode(port,cookie,2);
            small.read(NODE+"block/41");
            assertThrows(IllegalArgumentException.class,()->small.read(BchNode.TIP));
            server.stop(0);
            var down=assertThrows(BchProviders.Unavailable.class,()->new BchNode(port,cookie,2).read(BchNode.TIP));
            assertEquals("NODE_UNREACHABLE",down.getMessage());
        } finally { server.stop(0); }
    }
}
