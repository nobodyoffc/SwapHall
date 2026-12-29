package org.freecash.swaphall;

import com.google.gson.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import javax.net.ssl.*;
import static org.freecash.swaphall.BchCheck.*;
import static org.freecash.swaphall.Model.*;

/**
 * Public Electrum (Fulcrum) servers for BCH, over TLS with certificate and host checks. Every
 * reply is checked by hashing: raw headers, raw transactions, Merkle branches. On each connection
 * the server's block at the BCH fork height must be BCH's, so a server for another chain is
 * skipped. The paths under {@link BchCheck#ELECTRUM}: {@code tip}, {@code header/HEIGHT},
 * {@code history/SCRIPTHASH}, {@code tx/TXID} and {@code merkle/TXID/HEIGHT}. One connection per
 * round: if no listed server passes the checks, or the connection fails, it is an outage.
 */
final class BchElectrum implements Get, AutoCloseable {
    static final String TIP=ELECTRUM+"tip";
    static final long FORK_HEIGHT=478_559;
    static final String FORK_HASH="000000000000000000651ef99cb9fcbe0dadde1d424bd9f15ff20136191a5eec";
    /** Checked from the test server on 2026-12-23: valid certificates and BCH's fork block. */
    static final List<String> DEFAULT_SERVERS=List.of("bch.loping.net:50002","bch.imaginary.cash:50002",
            "fulcrum.greyh.at:50002","bch.soul-dev.com:50002","cashnode.bch.ninja:50002","bch.cyberbits.eu:50002");
    private static final int MAX_LINE=8*1024*1024;

    interface Dialer { Socket open(String host,int port) throws IOException; }
    static final Dialer TLS=(host,port)->{
        var raw=new Socket();
        raw.connect(new InetSocketAddress(host,port),10_000);
        raw.setSoTimeout(20_000);
        var tls=(SSLSocket)((SSLSocketFactory)SSLSocketFactory.getDefault()).createSocket(raw,host,port,true);
        var params=tls.getSSLParameters();
        params.setEndpointIdentificationAlgorithm("HTTPS");
        tls.setSSLParameters(params);
        tls.startHandshake();
        return tls;
    };

    private final List<String> servers;
    private final Dialer dialer;
    private final int limit;
    private final String forkHash;
    private final long forkHeight;
    private final boolean mergeMined;
    private Socket socket;
    private OutputStream out;
    private InputStream in;
    private long id;
    /** Requests sent and not yet read, and answers that came before their turn. */
    private final Set<Long> open=new HashSet<>();
    private final Map<Long,JsonObject> early=new HashMap<>();
    int requests;
    String failureCode, server;

    BchElectrum(List<String> servers,Dialer dialer,int limit) { this(servers,dialer,limit,FORK_HASH); }
    BchElectrum(List<String> servers,Dialer dialer,int limit,String forkHash) { this(servers,dialer,limit,FORK_HEIGHT,forkHash,false); }
    /** Another chain's servers, recognized by their block at {@code height}. {@code mergeMined}: mining data may follow a header's 80 bytes. */
    BchElectrum(List<String> servers,Dialer dialer,int limit,long height,String hash,boolean mergeMined) {
        require(!servers.isEmpty() && limit>0 && hex(hash),"Invalid Electrum settings");
        this.forkHash=hash;
        this.forkHeight=height;
        this.mergeMined=mergeMined;
        for (String s:servers) require(s.matches("[a-z0-9.-]+:[0-9]{1,5}"),"Invalid Electrum server");
        this.servers=List.copyOf(servers);
        this.dialer=dialer;
        this.limit=limit;
    }

    /** ELECTRUM_SERVERS: "default" or a comma-separated host:port list; null when unset. */
    static BchElectrum fromEnvironment(int limit) {
        String list=System.getenv("ELECTRUM_SERVERS");
        if (list==null || list.isBlank()) return null;
        List<String> servers=list.trim().equals("default")?DEFAULT_SERVERS:
                Arrays.stream(list.split(",")).map(String::trim).filter(s->!s.isEmpty()).toList();
        return new BchElectrum(servers,TLS,limit);
    }

    @Override public JsonObject read(String url) throws Exception {
        failureCode=null;
        require(url.startsWith(ELECTRUM),"Not an Electrum path");
        String[] p=url.substring(ELECTRUM.length()).split("/",-1);
        connect();
        switch (p[0]) {
            case "tip" -> {
                require(p.length==1,"Unknown Electrum path");
                var tip=call("blockchain.headers.subscribe").getAsJsonObject();
                var row=new JsonObject();
                row.add("height",tip.get("height"));
                row.add("hex",plain(tip.get("hex")));
                return row;
            }
            case "header" -> {
                require(p.length==2 && p[1].matches("0|[1-9][0-9]{0,8}"),"Unknown Electrum path");
                return header(Long.parseLong(p[1]));
            }
            case "history" -> {
                require(p.length==2 && hex(p[1]),"Unknown Electrum path");
                var row=new JsonObject();
                row.add("history",call("blockchain.scripthash.get_history",new JsonPrimitive(p[1])).getAsJsonArray());
                return row;
            }
            case "tx" -> {
                require(p.length==2 && hex(p[1]),"Unknown Electrum path");
                var row=new JsonObject();
                row.add("hex",call("blockchain.transaction.get",new JsonPrimitive(p[1]),new JsonPrimitive(false)));
                return row;
            }
            case "merkle" -> {
                require(p.length==3 && hex(p[1]) && p[2].matches("[1-9][0-9]{0,8}"),"Unknown Electrum path");
                return call("blockchain.transaction.get_merkle",new JsonPrimitive(p[1]),
                        new JsonPrimitive(Long.parseLong(p[2]))).getAsJsonObject();
            }
            default -> throw new IllegalArgumentException("Unknown Electrum path");
        }
    }

    private JsonObject header(long height) throws IOException {
        var row=new JsonObject();
        row.addProperty("height",height);
        row.add("hex",plain(call("blockchain.block.header",new JsonPrimitive(height))));
        return row;
    }
    /** The 80 bytes the block's hash covers. */
    private JsonElement plain(JsonElement header) {
        if (!mergeMined || header==null || !header.isJsonPrimitive()) return header;
        String hex=header.getAsString();
        return hex.length()<=160?header:new JsonPrimitive(hex.substring(0,160));
    }

    /** The raw headers from..to, asked for together so that many take few round trips. */
    List<String> headers(long from,long to) throws IOException {
        connect();
        List<String> out=new ArrayList<>();
        for (long start=from;start<=to;start+=50) {
            List<Long> sent=new ArrayList<>();
            for (long h=start;h<=Math.min(to,start+49);h++) sent.add(send("blockchain.block.header",new JsonPrimitive(h)));
            for (long one:sent) out.add(plain(receive(one)).getAsString());
        }
        return out;
    }

    private void connect() throws IOException {
        if (socket!=null) return;
        for (String s:servers) {
            int colon=s.lastIndexOf(':');
            try {
                socket=dialer.open(s.substring(0,colon),Integer.parseInt(s.substring(colon+1)));
                out=socket.getOutputStream();
                in=new BufferedInputStream(socket.getInputStream());
                call("server.version",new JsonPrimitive("SwapHall"),new JsonPrimitive("1.4"));
                var fork=BlockProof.rawHeader(header(forkHeight).get("hex").getAsString());
                if (!forkHash.equals(fork.hash())) throw new IOException("A server of another chain");
                server=s;
                return;
            } catch (IOException | RuntimeException e) {
                close();
            }
        }
        failureCode="ELECTRUM_UNAVAILABLE";
        throw new BchProviders.Unavailable(failureCode);
    }

    /** Relays one signed transaction; the server's reply must be its ID. */
    String broadcast(String raw) throws IOException {
        connect();
        var reply=call("blockchain.transaction.broadcast",new JsonPrimitive(raw));
        require(reply.isJsonPrimitive() && reply.getAsJsonPrimitive().isString(),"Unexpected broadcast reply");
        return reply.getAsString();
    }

    private JsonElement call(String method,JsonElement... params) throws IOException {
        return receive(send(method,params));
    }
    private long send(String method,JsonElement... params) throws IOException {
        require(requests<limit,"Electrum request budget reached");
        requests++;
        var body=new JsonObject();
        body.addProperty("jsonrpc","2.0");
        body.addProperty("id",++id);
        body.addProperty("method",method);
        var list=new JsonArray();
        for (var p:params) list.add(p);
        body.add("params",list);
        try {
            out.write((body+"\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException e) {
            close();
            failureCode="CONNECTION_FAILED";
            throw new BchProviders.Unavailable(failureCode);
        }
        open.add(id);
        return id;
    }
    private JsonElement receive(long id) throws IOException {
        JsonObject reply;
        try {
            reply=early.remove(id);
            for (int notices=0;reply==null;) {
                var next=JsonParser.parseString(line()).getAsJsonObject();
                if (next.has("method") && !next.has("id")) {
                    // A notice of a new block may come before the answer.
                    if (++notices>100) throw new IOException("Only notices");
                } else if (next.has("id") && !next.get("id").isJsonNull() && next.get("id").getAsLong()!=id
                        && open.contains(next.get("id").getAsLong())) early.put(next.get("id").getAsLong(),next);
                else reply=next;
            }
            open.remove(id);
        } catch (SocketTimeoutException e) {
            close();
            failureCode="REQUEST_TIMEOUT";
            throw new BchProviders.Unavailable(failureCode);
        } catch (IOException e) {
            close();
            failureCode="CONNECTION_FAILED";
            throw new BchProviders.Unavailable(failureCode);
        } catch (RuntimeException e) {
            close();
            failureCode="INVALID_REPLY";
            throw new IOException("Unreadable Electrum reply");
        }
        require(reply.has("id") && reply.get("id").getAsLong()==id,"Electrum reply out of order");
        var error=reply.get("error");
        if (error!=null && !error.isJsonNull()) {
            failureCode="ELECTRUM_ERROR";
            throw new IOException("Electrum error");
        }
        require(reply.has("result") && !reply.get("result").isJsonNull(),"Missing Electrum result");
        return reply.get("result");
    }

    private String line() throws IOException {
        var buffer=new ByteArrayOutputStream();
        for (;;) {
            int c=in.read();
            if (c<0) throw new EOFException("Electrum connection closed");
            if (c=='\n') return buffer.toString(StandardCharsets.UTF_8);
            if (buffer.size()>=MAX_LINE) throw new IOException("Electrum reply too large");
            buffer.write(c);
        }
    }

    @Override public void close() {
        try { if (socket!=null) socket.close(); } catch (IOException ignored) {}
        socket=null;
        out=null;
        in=null;
        open.clear();
        early.clear();
    }
}
