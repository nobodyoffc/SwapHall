package org.freecash.swaphall;

import core.crypto.KeyTools;
import data.fchData.Freer;
import data.feipData.Service;
import fapi.chain.ChainUnavailableException;
import fapi.chain.UpstreamChainSource;
import fapi.client.FapiClient;

import java.util.*;
import java.util.function.Supplier;

import static org.freecash.swaphall.Model.*;

/**
 * Read-only review of a local candidate against current BASE records.
 * A match is neither FEIP history verification nor permission to trade.
 */
public final class RegistrationCheck {
    private RegistrationCheck() {}
    public enum Result { MISSING, MISMATCH, INACTIVE, CURRENT_FIELDS_MATCH }
    public record Review(String sid, Result result) {}

    public static List<Review> review(Config config, String expectedDealerDid, Supplier<FapiClient> supplier) {
        require(hex(expectedDealerDid),"Pin the supported SwapDealer document DID");
        FapiClient client = supplier.get();
        if (client == null) throw new ChainUnavailableException("BASE unavailable");
        UpstreamChainSource chain = new UpstreamChainSource(()->client,"SwapHall BASE");
        List<String> sids = config.dealers().stream().map(Dealer::sid).toList();
        Map<String,Service> services = chain.services(sids);
        List<Review> reviews = new ArrayList<>();
        for (Dealer d : config.dealers()) {
            Service service = services.get(d.sid());
            Freer identity = service == null ? null : client.getFreer(d.fch().dealer());
            reviews.add(new Review(d.sid(),compare(d,expectedDealerDid,service,identity)));
        }
        return List.copyOf(reviews);
    }

    static Result compare(Dealer d, String expectedDid, Service service, Freer identity) {
        if (service == null || identity == null || service.getActive() == null || service.getClosed() == null)
            return Result.MISSING;
        if (!service.getActive() || service.getClosed()) return Result.INACTIVE;
        if (!d.sid().equals(service.getId()) || !d.owner().equals(service.getOwner())
                || !"SWAP_DEALER@No1_NrC7".equals(service.getType())
                || !d.fch().dealer().equals(service.getDealer()) || d.owner().equals(service.getDealer())
                || !d.fch().dealer().equals(identity.getId()) || !d.owner().equals(identity.getMaster())
                || service.getServices() == null || !service.getServices().contains(d.swapHallId())
                || !(service.getParams() instanceof Map<?,?> params)
                || !d.swapHallId().equals(params.get("swapHallId"))
                || !hex(expectedDid) || !(params.get("protocolDids") instanceof List<?> dids) || !dids.contains(expectedDid)
                || !matchesFid(service.getDealerPubkey(),d.fch().dealer())
                || !matchesFid(params.get("vaultPubkey"),d.fch().vault())
                || !matchesFid(params.get("recoveryPubkey"),d.fch().recovery())
                || !pairedAddresses(d)
                || !startMatches(params,d)
                || !(params.get("limits") instanceof Map<?,?> limits) || limits.size() != 2
                || !limitsMatch(limits.get("FCH"),d.fch()) || !limitsMatch(limits.get(d.quote().name()),d.side(d.quote())))
            return Result.MISMATCH;
        return Result.CURRENT_FIELDS_MATCH;
    }

    // The published start, or its absence, is the watched one. Only a service naming FBSP1V5 has one.
    private static boolean startMatches(Map<?,?> params, Dealer d) {
        Side other = d.side(d.quote());
        if (!params.containsKey("start")) return d.fch().start() == null && other.start() == null;
        return params.get("start") instanceof Map<?,?> s && s.size() == 2 && d.fch().start() != null && other.start() != null
                && params.get("protocolDids") instanceof List<?> dids && dids.contains(Setup.DEALER_V5_DID)
                && Long.toString(d.fch().start()).equals(s.get("FCH")) && Long.toString(other.start()).equals(s.get(d.quote().name()));
    }

    // The published asset limits, as decimal strings, equal the watched side's.
    private static boolean limitsMatch(Object published, Side side) {
        return published instanceof Map<?,?> l && l.keySet().equals(ServiceHistory.LIMIT_FIELDS)
                && Long.toString(side.confirmations()).equals(l.get("confirmations"))
                && Long.toString(side.feeRate()).equals(l.get("feeRate"))
                && Long.toString(side.minOutput()).equals(l.get("minOutput"))
                && Long.toString(side.exposureBps()).equals(l.get("exposureBps"));
    }

    private static boolean matchesFid(Object publicKey, String fid) {
        return publicKey instanceof String value && value.matches("0[23][0-9a-fA-F]{64}")
                && fid.equals(KeyTools.pubkeyToFchAddr(value));
    }

    /** The address of an FID's key on a chain, as the hall's configuration writes it. */
    static String address(Network n, String fid) {
        byte[] hash=KeyTools.addrToHash160(fid);
        return switch (n) {
            case FCH -> fid;
            case BCH -> KeyTools.hash160ToBchBech32Addr(hash);
            case DOGE -> KeyTools.hash160ToDogeAddr(hash);
        };
    }

    /** Each role uses the same P2PKH key hash on both networks. Does not prove control. */
    static boolean pairedAddresses(Dealer d) {
        for (Role role:Role.values()) {
            String fid=d.fch().address(role);
            FchHistory.validateAddress(fid);
            if (!address(d.quote(),fid).equals(d.side(d.quote()).address(role))) return false;
        }
        // Earlier dealer addresses pair the same way, in the same order.
        var fch=d.fch().previousDealers();
        var other=d.side(d.quote()).previousDealers();
        if (fch.size()!=other.size()) return false;
        for (int i=0;i<fch.size();i++) {
            FchHistory.validateAddress(fch.get(i).dealer());
            if (!address(d.quote(),fch.get(i).dealer()).equals(other.get(i).dealer()))
                return false;
        }
        return true;
    }
}
