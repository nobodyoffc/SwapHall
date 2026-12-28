package org.freecash.swaphall;

import config.Settings;
import data.fcData.Module;
import data.fchData.Block;
import data.feipData.Service;
import data.feipData.ServiceType;
import fapi.client.FapiClient;
import fapi.service.FapiServer;
import fudp.node.FudpNode;
import fudp.node.NodeConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

import static org.freecash.swaphall.Model.*;

/**
 * The hall as a light FAPI server on its FUDP node, with the hall key. It runs FC-JDK's own
 * request handling and economics (balances, credit, recharge to the hall's FID, per-KB prices)
 * for the {@link SwapComponent}, and reads the FCH chain for recharges from a pinned FAPI
 * server. The older dealer services on the same node, {@code swaphall.delivery} and
 * {@code swaphall.status}, still go to {@link FudpDelivery}. Nothing here signs or sends a
 * transaction: FAPI's settlement only keeps its own accounts.
 */
final class HallFapi implements AutoCloseable {
    /** The FCH source the recharge scanner reads through. */
    static final String UPSTREAM = "fudp://fapi.cid.cash:8500";

    private final FudpNode node;
    private final FapiServer server;
    private final FudpDelivery legacy;
    private final ReadSession upstreamSession;

    /**
     * @param pricePerKB the hall's price for priced calls, in FCH per KB, as a Service declares it
     * @param fchTip     the hall's current FCH tip, for FAPI's best-height fields
     * @param upstreamUrl the pinned FAPI server recharges are read through, normally {@link #UPSTREAM};
     *                    null for none (tests), when no recharge is credited
     */
    HallFapi(Config config, byte[] hallKey, int port, Path dataDir, HallHttp reads, FudpDelivery.Handler deliver,
             BooleanSupplier serving, String pricePerKB, LongSupplier fchTip, String upstreamUrl) throws Exception {
        require(hallKey.length == 32, "Invalid hall key");
        require(pricePerKB != null && pricePerKB.matches("0|0?\\.[0-9]{1,8}|[1-9][0-9]*(\\.[0-9]{1,8})?"), "Invalid price per KB");
        Files.createDirectories(dataDir);
        // A FAPI client learns the service from the node's pong, as on any FAPI server (FAPI5).
        var advertiser = new java.util.concurrent.atomic.AtomicReference<FapiServer>();
        node = new FudpNode(hallKey, new NodeConfig().setPort(port).setDataDir(dataDir.resolve("fudp").toString())
                .setAutoAcceptFiles(false).setMaxFileSize(0).setRequestTimeoutMs(30_000)
                .setPongDataProvider(peer -> advertiser.get() == null ? new byte[0] : advertiser.get().buildAdvertiseData(peer)));
        String hallFid = node.getLocalFid();
        FapiClient upstream = null;
        if (upstreamUrl != null) {
            upstreamSession = new ReadSession();
            upstream = upstreamSession.registry(upstreamUrl);
        } else upstreamSession = null;

        Service service = new Service();
        service.setId(config.hallId());
        service.setStdName("SwapHall");
        service.setType("FAPI@No1_NrC7");
        service.setDealerPubkey(java.util.HexFormat.of().formatHex(core.crypto.KeyTools.prikeyToPubkey(hallKey)));
        service.setDealer(hallFid);                    // recharges are paid to the hall's FID
        service.setComponents(List.of(SwapComponent.TYPE));
        service.setPricePerKB(pricePerKB);
        legacy = new FudpDelivery(config, node, deliver, serving::getAsBoolean);
        server = new Server(service, new HallSettings(service, hallFid, dataDir.resolve("fapi"), upstream, fchTip), legacy);
        server.setFudpNode(node);
        server.initialize();
        server.registerComponent(new SwapComponent(config, reads, deliver, serving));
        advertiser.set(server);
        node.setEventListener(server);
    }

    void start() throws Exception { node.start(); }
    String fid() { return node.getLocalFid(); }
    FapiServer server() { return server; }

    @Override public void close() throws IOException {
        try {
            legacy.close();
            server.stopComponents();
            server.closeBalanceManager();
            if (server.getBlockEventDispatcher() != null) server.getBlockEventDispatcher().close();
        } catch (Exception e) {
            throw new IOException(e);
        } finally {
            node.stop();
            if (upstreamSession != null) upstreamSession.close();
        }
    }

    /** FC-JDK's FAPI server, except that the dealer's older FUDP services keep their handler. */
    private static final class Server extends FapiServer {
        private final FudpDelivery legacy;
        Server(Service service, Settings settings, FudpDelivery legacy) {
            super(service, null, null, settings);
            this.legacy = legacy;
        }
        @Override public void onRequestReceived(String peerId, long connectionId, long requestId, String serviceName, byte[] data) {
            if (FudpDelivery.handles(serviceName)) legacy.onRequest(peerId, connectionId, requestId, serviceName, data);
            else super.onRequestReceived(peerId, connectionId, requestId, serviceName, data);
        }
    }

    /** What the FAPI server reads from its settings, from the hall's own configuration: no interactive setup. */
    static final class HallSettings extends Settings {
        private final Service service;
        private final String fid;
        private final Path dbDir;
        private final FapiClient upstream;
        private final LongSupplier tip;
        private final Map<String, Object> map = new HashMap<>();

        HallSettings(Service service, String fid, Path dbDir, FapiClient upstream, LongSupplier tip) throws IOException {
            super(null, (Map<String, Object>) null, (List<Module>) null);
            Files.createDirectories(dbDir);
            this.service = service;
            this.fid = fid;
            this.dbDir = dbDir;
            this.upstream = upstream;
            this.tip = tip;
        }
        @Override public Service getService() { return service; }
        @Override public String getSid() { return service.getId(); }
        @Override public String getMainFid() { return fid; }
        @Override public String getDbDir() { return dbDir.toString() + "/"; }
        @Override public Map<String, Object> getSettingMap() { return map; }
        /** A light server: no Elasticsearch or node of its own. */
        @Override public Object getClient(ServiceType type) { return null; }
        @Override public FapiClient getUpstreamFapiClient() { return upstream; }
        @Override public Long getBestHeight() { return tip.getAsLong(); }
        @Override public Block getBestBlock() {
            Block b = new Block();
            b.setHeight(tip.getAsLong());
            return b;
        }
        @Override public byte[] getSymkey() { return null; }
    }
}
