package org.freecash.swaphall;

import com.google.gson.*;
import org.junit.jupiter.api.Test;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import static org.freecash.swaphall.BchCheck.ELECTRUM;
import static org.junit.jupiter.api.Assertions.*;

class BchElectrumTest {
    // Stand-ins for the block at the BCH fork height: the expected one and another chain's.
    static final String FORK=HexFormat.of().formatHex(BlockProof.headerBytes("20000000",Model.digest("a"),Model.digest("b"),7,1,1));
    static final String OTHER=HexFormat.of().formatHex(BlockProof.headerBytes("20000000",Model.digest("a"),Model.digest("c"),7,1,1));
    static final String FORK_HASH=BlockProof.rawHeader(FORK).hash();

    /** A line-based JSON-RPC server on the loopback interface, answering from a fixed table. */
    static final class Fake implements AutoCloseable {
        final ServerSocket socket=new ServerSocket(0,4,InetAddress.getLoopbackAddress());
        final List<String> methods=new CopyOnWriteArrayList<>();
        volatile boolean bch=true, dropOnHistory=false;
        Fake() throws IOException {
            var t=new Thread(()->{
                while (!socket.isClosed()) {
                    try (Socket s=socket.accept()) { serve(s); }
                    catch (IOException ignored) {}
                }
            });
            t.setDaemon(true);
            t.start();
        }
        private void serve(Socket s) throws IOException {
            var in=new BufferedReader(new InputStreamReader(s.getInputStream(),StandardCharsets.UTF_8));
            var out=s.getOutputStream();
            for (String line;(line=in.readLine())!=null;) {
                var call=JsonParser.parseString(line).getAsJsonObject();
                String method=call.get("method").getAsString();
                methods.add(method);
                var params=call.getAsJsonArray("params");
                var reply=new JsonObject();
                reply.add("id",call.get("id"));
                switch (method) {
                    case "server.version" -> reply.add("result",JsonParser.parseString("['Fulcrum 2.1.4','1.4']"));
                    case "blockchain.block.header" -> {
                        long h=params.get(0).getAsLong();
                        reply.addProperty("result",h==BchElectrum.FORK_HEIGHT?(bch?FORK:OTHER):HistoryTest.headerHex);
                    }
                    case "blockchain.headers.subscribe" ->
                        reply.add("result",JsonParser.parseString("{'height':41,'hex':'"+HistoryTest.headerHex+"'}"));
                    case "blockchain.scripthash.subscribe" -> {
                        if (dropOnHistory) return;
                        reply.addProperty("result",Model.digest(HistoryTest.tx+":41:"));
                    }
                    case "blockchain.scripthash.get_history" -> {
                        if (dropOnHistory) return;
                        reply.add("result",JsonParser.parseString("[{'tx_hash':'"+HistoryTest.tx+"','height':41}]"));
                    }
                    case "blockchain.transaction.get" -> {
                        assertFalse(params.get(1).getAsBoolean());
                        if (params.get(0).getAsString().equals(HistoryTest.tx)) reply.addProperty("result",HistoryTest.txHex);
                        else reply.add("error",JsonParser.parseString("{'code':2,'message':'not found'}"));
                    }
                    case "blockchain.transaction.get_merkle" ->
                        reply.add("result",JsonParser.parseString("{'block_height':41,'pos':1,'merkle':['"+HistoryTest.coin+"']}"));
                    default -> reply.add("error",JsonParser.parseString("{'code':-32601,'message':'unknown'}"));
                }
                out.write((reply+"\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        }
        String address() { return "localhost:"+socket.getLocalPort(); }
        @Override public void close() throws IOException { socket.close(); }
    }

    static final BchElectrum.Dialer PLAIN=(host,port)->{
        var s=new Socket();
        s.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(),port),2000);
        s.setSoTimeout(3000);
        return s;
    };

    @Test void usesTheFirstServerOnTheBchChainAndChecksPaths() throws Exception {
        try (var other=new Fake();var right=new Fake()) {
            other.bch=false;
            try (var e=new BchElectrum(List.of(other.address(),right.address()),PLAIN,40,FORK_HASH)) {
                assertEquals(41,e.read(BchElectrum.TIP).get("height").getAsLong());
                assertEquals(right.address(),e.server);
                assertFalse(other.methods.contains("blockchain.headers.subscribe"));
                assertEquals(HistoryTest.headerHex,e.read(ELECTRUM+"header/41").get("hex").getAsString());
                assertEquals(HistoryTest.tx,e.read(ELECTRUM+"history/"+"ab".repeat(32))
                        .getAsJsonArray("history").get(0).getAsJsonObject().get("tx_hash").getAsString());
                assertEquals(HistoryTest.txHex,e.read(ELECTRUM+"tx/"+HistoryTest.tx).get("hex").getAsString());
                assertEquals(1,e.read(ELECTRUM+"merkle/"+HistoryTest.tx+"/41").get("pos").getAsInt());
                // A server error stops the round; it is not an outage another provider may cover.
                var error=assertThrows(IOException.class,()->e.read(ELECTRUM+"tx/"+HistoryTest.parent));
                assertFalse(error instanceof BchProviders.Unavailable);
                for (String bad:List.of(ELECTRUM+"block/41",ELECTRUM+"merkle/"+HistoryTest.tx+"/0",
                        ELECTRUM+"history/xyz","https://example.org/"))
                    assertThrows(IllegalArgumentException.class,()->e.read(bad),bad);
                // A dropped connection is an outage.
                right.dropOnHistory=true;
                var dropped=assertThrows(BchProviders.Unavailable.class,()->e.read(ELECTRUM+"history/"+"cd".repeat(32)));
                assertEquals("CONNECTION_FAILED",dropped.getMessage());
            }
            // Only servers on another chain: an outage before any data is read.
            try (var e=new BchElectrum(List.of(other.address()),PLAIN,40,FORK_HASH)) {
                var none=assertThrows(BchProviders.Unavailable.class,()->e.read(BchElectrum.TIP));
                assertEquals("ELECTRUM_UNAVAILABLE",none.getMessage());
            }
            // The real fork hash is the default: the stand-in header does not pass it.
            right.dropOnHistory=false;
            try (var e=new BchElectrum(List.of(right.address()),PLAIN,40)) {
                assertThrows(BchProviders.Unavailable.class,()->e.read(BchElectrum.TIP));
            }
            // The per-round request budget: version, fork header, tip.
            try (var small=new BchElectrum(List.of(right.address()),PLAIN,3,FORK_HASH)) {
                small.read(BchElectrum.TIP);
                assertThrows(IllegalArgumentException.class,()->small.read(BchElectrum.TIP));
            }
        }
        assertThrows(IllegalArgumentException.class,()->new BchElectrum(List.of("bad host:1"),PLAIN,5));
    }
}
