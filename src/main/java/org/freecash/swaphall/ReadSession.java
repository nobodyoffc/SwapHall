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

/**
 * One transport identity shared by both peers: a temporary one, or the hall key where the operator lets the hall
 * pay its FAPI servers. No wallet settings or recharge.
 */
final class ReadSession implements AutoCloseable {
    /** The hall key's credit at the FAPI servers, while the operator has switched its own payments on. */
    interface Account {
        byte[] key();
        boolean usable();
        void refused();
    }
    static volatile Account account;

    /** For the scans: under the hall key while it has credit, else under a temporary key as without an account. */
    static ReadSession scans() throws IOException {
        var a=account;
        return a==null || !a.usable()?new ReadSession():new ReadSession(a.key(),a);
    }

    private final byte[] key;
    private final Account payer;
    private final Path dir;
    private final FudpNode node;

    ReadSession() throws IOException { this(random(),null); }
    ReadSession(byte[] own) throws IOException { this(own.clone(),null); }
    private static byte[] random() {
        byte[] key=new byte[32];
        new SecureRandom().nextBytes(key);
        return key;
    }
    private ReadSession(byte[] key,Account payer) throws IOException {
        this.key=key;
        this.payer=payer;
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
        return new Metered(node,connected,limit,payer);
    }

    static final class Metered extends FapiClient {
        private final int limit;
        private final Account payer;
        int queries;
        int failedQueries;
        long queryNanos;
        long reportedCharge;
        String monitorHost, phase;
        final List<MonitorSources.Operation> operations=new ArrayList<>();

        Metered(FudpNode node,FapiClient peer,int limit,Account payer) {
            super(node,peer.getServicePeerId(),peer.getServiceSid(),8,null);
            this.limit=limit;
            this.payer=payer;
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
                // The next round reads under a temporary key again.
                if (payer!=null && response!=null && Integer.valueOf(fapi.FapiCode.PAYMENT_REQUIRED).equals(response.getCode())) payer.refused();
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
