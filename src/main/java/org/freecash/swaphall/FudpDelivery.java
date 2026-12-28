package org.freecash.swaphall;

import com.google.gson.Gson;
import fudp.message.ResponseMessage;
import fudp.node.FudpNode;
import fudp.node.NodeConfig;
import fudp.node.NodeEventListener;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.freecash.swaphall.Model.*;

/**
 * Dealer deliveries over FUDP. The hall's node runs with the hall key, so a dealer reaches it by
 * the hall's published public key, with no certificate, token or tunnel. Every FUDP packet is
 * ECDH-encrypted between the two keys, and FUDP names the sender by the FID of the key that
 * decrypted it, so a request is taken only from a dealer FID in the hall's configuration
 * (the FID the registration check confirms against the dealer's on-chain service). The
 * delivery then goes through the same check as the HTTP relay.
 */
final class FudpDelivery implements AutoCloseable {
    static final String SERVICE = "swaphall.delivery";
    /** For a dealer to check its link: the hall answers with the dealer's SID and whether it is serving. */
    static final String STATUS = "swaphall.status";

    interface Handler { HallHttp.Response deliver(String sid, byte[] body) throws Exception; }
    interface Status { boolean serving(); }

    private static final Gson JSON = new Gson();
    private final FudpNode node;
    private final boolean ownNode;
    private final Handler handler;
    private final Status status;
    private final Map<String,String> dealers = new HashMap<>();
    private final ExecutorService workers = new ThreadPoolExecutor(1,2,30,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16),new ThreadPoolExecutor.AbortPolicy());

    FudpDelivery(Config config, byte[] hallKey, int port, Path dataDir, Handler handler, Status status)
            throws java.io.IOException {
        require(hallKey.length==32,"Invalid hall key");
        NodeConfig cfg = new NodeConfig().setPort(port).setDataDir(dataDir.toString())
                .setAutoAcceptFiles(false).setMaxFileSize(0).setRequestTimeoutMs(30_000);
        this.node = new FudpNode(hallKey, cfg);
        this.ownNode = true;
        this.handler = handler;
        this.status = status;
        dealers(config);
        node.setEventListener(new NodeEventListener() {
            @Override public void onRequestReceived(String peerId, long connectionId, long requestId,
                                                    String serviceName, byte[] data) {
                if (!handles(serviceName)) { reply(peerId,connectionId,requestId,404,"Unknown service"); return; }
                onRequest(peerId,connectionId,requestId,serviceName,data);
            }
        });
    }

    /**
     * On a node another listener owns: the hall's FAPI server, which hands this the requests for
     * {@link #handles} services and keeps the rest.
     */
    FudpDelivery(Config config, FudpNode node, Handler handler, Status status) {
        this.node = node;
        this.ownNode = false;
        this.handler = handler;
        this.status = status;
        dealers(config);
    }

    private void dealers(Config config) {
        for (Dealer d : config.dealers()) require(dealers.put(d.fch().dealer(),d.sid())==null,"Duplicate dealer FID");
    }

    static boolean handles(String serviceName) { return SERVICE.equals(serviceName) || STATUS.equals(serviceName); }

    void onRequest(String peerId, long connectionId, long requestId, String serviceName, byte[] data) {
        String sid = dealers.get(peerId);
        if (sid == null) { reply(peerId,connectionId,requestId,403,"Not a dealer of this hall"); return; }
        if (STATUS.equals(serviceName)) {
            send(peerId,connectionId,requestId,new HallHttp.Response(200,
                    Map.of("sid",sid,"dealer",peerId,"hall",node.getLocalFid(),"serving",status.serving())));
            return;
        }
        try {
            workers.submit(() -> {
                HallHttp.Response r;
                try { r = handler.deliver(sid, data); }
                catch (Exception e) { r = new HallHttp.Response(500,Map.of("error","Relay failed")); }
                send(peerId,connectionId,requestId,r);
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            reply(peerId,connectionId,requestId,503,"Busy");
        }
    }

    void start() throws Exception { node.start(); }
    String fid() { return node.getLocalFid(); }

    private void reply(String peer, long connection, long request, int code, String error) {
        send(peer,connection,request,new HallHttp.Response(code,Map.of("error",error)));
    }

    /** The reply carries the HTTP-style code in its body; FUDP's own status is 0 only for 200. */
    private void send(String peer, long connection, long request, HallHttp.Response r) {
        var body = new HashMap<String,Object>();
        body.put("code", r.code());
        body.put("body", r.body());
        try {
            node.respond(peer, connection, request,
                    r.code()==200 ? ResponseMessage.STATUS_SUCCESS : r.code(), JSON.toJson(body).getBytes(UTF_8));
        } catch (Exception ignored) {
            // The dealer sees no reply and treats the outcome as unknown, which is safe.
        }
    }

    @Override public void close() {
        workers.shutdown();
        if (ownNode) node.stop();
    }
}
