package org.freecash.swaphall;

import data.apipData.Fcdsl;
import fapi.client.FapiClient;
import fapi.message.FapiResponse;
import fudp.node.FudpNode;
import fudp.node.NodeConfig;

import java.io.IOException;
import java.nio.file.*;
import java.security.SecureRandom;
import java.util.*;

/** One temporary transport identity shared by both peers. No wallet settings or recharge. */
final class ReadSession implements AutoCloseable {
    private final byte[] key = new byte[32];
    private final Path dir;
    private final FudpNode node;

    ReadSession() throws IOException {
        new SecureRandom().nextBytes(key);
        dir = Files.createTempDirectory("swaphall-fudp-");
        NodeConfig cfg = new NodeConfig().setPort(0).setDataDir(dir.toString())
                .setAutoAcceptFiles(false).setMaxFileSize(0).setRequestTimeoutMs(8000);
        node = new FudpNode(key,cfg);
        node.start();
    }

    FapiClient connect(String url) throws IOException {
        return connect(url,4);
    }

    /** The two FCH sources, pinned by the service SID and peer FID their owner published. */
    record Pin(String sid, String peer) {}
    static final Map<String,Pin> FAPI = Map.of(
            "fapi.freecash.org", new Pin("0093f09ad32743bd9df1d89718d42b43e335b52166755690b56ee5d45050a1da",
                    "FEvXvcmX9rrkGVkqPJeQ3zVLQYnvtnfapi"),     // Nice FAPI
            "fapi.cid.cash", new Pin("65c475ac49f3e69587da1bac4ba196c0aa7be99a8684a790505b92169beec9b3",
                    "FPYoNSZLRfoVEEamoTeMJNMJk82hDjfapi"));    // Fast FAPI

    /** The pin for a FAPI address. An unknown host is refused before any traffic. */
    static Pin pin(String url) throws IOException {
        if (!url.startsWith("fudp://") || !url.endsWith(":8500")) throw new IOException("Unpinned FAPI address");
        Pin pin = FAPI.get(url.substring(7,url.length()-5));
        if (pin == null) throw new IOException("Unpinned FAPI host");
        return pin;
    }

    /** A server at a pinned host must report the published identity. */
    static void requireIdentity(Pin pin, String sid, String peer) throws IOException {
        if (!pin.sid().equals(sid) || !pin.peer().equals(peer)) throw new IOException("FAPI server identity changed");
    }

    /** A pinned server for the registration review: one service and one identity read per dealer, unmetered. */
    FapiClient registry(String url) throws IOException {
        return open(url,pin(url));
    }

    /** The same pinned server for the top-up scan, which must tell a dealer's hall fee from a top-up. */
    FapiClient topUps(String url,java.util.function.Supplier<List<Model.Config>> pairs) throws IOException {
        return new FeeSource.TopUps(node,registry(url),pairs);
    }

    /** A FAPI server at any address, which must answer under the identity its owner published. */
    FapiClient open(String url,Pin pin) throws IOException {
        FapiClient connected = FapiClient.bootstrapFromUrl(node,url,null,4500,4500);
        if (connected == null) throw new IOException("FUDP handshake failed");
        requireIdentity(pin,connected.getServiceSid(),connected.getServicePeerId());
        return connected;
    }

    Metered connect(String url,int limit) throws IOException {
        // Paid queries: at most 40 per connection; the monitor's catch-up uses up to 35.
        if (limit<1 || limit>40) throw new IllegalArgumentException("Invalid query budget");
        Pin pin = pin(url);
        FapiClient connected = FapiClient.bootstrapFromUrl(node,url,null,4500,4500);
        if (connected == null) throw new IOException("FUDP handshake failed");
        requireIdentity(pin,connected.getServiceSid(),connected.getServicePeerId());
        return new Metered(node,connected,limit);
    }

    static final class Metered extends FapiClient {
        private final int limit;
        int queries;
        int failedQueries;
        long queryNanos;
        long reportedCharge;
        String monitorHost, phase;
        final List<MonitorSources.Operation> operations=new ArrayList<>();

        Metered(FudpNode node,FapiClient peer,int limit) {
            super(node,peer.getServicePeerId(),peer.getServiceSid(),8,null);
            this.limit=limit;
            if (getAutoRechargeManager()!=null) throw new IllegalStateException("Recharge enabled");
        }
        @Override public FapiResponse query(String api,Fcdsl query) {
            if (!"base.search".equals(api) || !Set.of("cash","block").contains(query.getEntity())
                    || queries>=limit) throw new IllegalStateException("Outside read-only budget");
            queries++;
            int before=failedQueries;
            long start=System.nanoTime();
            FapiResponse response;
            try {
                response=super.query(api,query);
                if (response==null || response.getCode()==null ||
                        response.getCode()!=fapi.FapiCode.SUCCESS && !FapiSource.countedEmpty(response)) failedQueries++;
            } catch (RuntimeException e) { failedQueries++; throw e; }
            finally {
                long elapsed=System.nanoTime()-start;
                queryNanos+=elapsed;
                if (monitorHost!=null) operations.add(new MonitorSources.Operation(monitorHost,
                        "cash".equals(query.getEntity())?"CASH":phase,elapsed/1_000_000,null,
                        failedQueries==before?"OK":"FAPI_QUERY_FAILED"));
            }
            if (response!=null && response.getCharged()!=null)
                reportedCharge=Math.addExact(reportedCharge,response.getCharged());
            return response;
        }
    }

    @Override public void close() throws IOException {
        try { node.stop(); }
        finally {
            Arrays.fill(key,(byte)0);
            try (var paths = Files.walk(dir)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
    }
}
