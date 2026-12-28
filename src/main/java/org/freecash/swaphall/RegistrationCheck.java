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
                || !(params.get("limits") instanceof Map<?,?> limits) || limits.size() != 2
                || !limitsMatch(limits.get("FCH"),d.fch()) || !limitsMatch(limits.get("BCH"),d.bch()))
            return Result.MISMATCH;
        return Result.CURRENT_FIELDS_MATCH;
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

    /** Each role uses the same P2PKH key hash on both networks. Does not prove control. */
    static boolean pairedAddresses(Dealer d) {
        for (Role role:Role.values()) {
            String fid=d.fch().address(role);
            FchHistory.validateAddress(fid);
            String cashAddr=KeyTools.hash160ToBchBech32Addr(KeyTools.addrToHash160(fid));
            if (!cashAddr.equals(d.bch().address(role))) return false;
        }
        // Earlier dealer addresses pair the same way, in the same order.
        var fch=d.fch().previousDealers();
        var bch=d.bch().previousDealers();
        if (fch.size()!=bch.size()) return false;
        for (int i=0;i<fch.size();i++) {
            FchHistory.validateAddress(fch.get(i).dealer());
            if (!KeyTools.hash160ToBchBech32Addr(KeyTools.addrToHash160(fch.get(i).dealer())).equals(bch.get(i).dealer()))
                return false;
        }
        return true;
    }
}
