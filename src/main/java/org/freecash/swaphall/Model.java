package org.freecash.swaphall;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** All amounts are integral base units, all timestamps are block seconds. */
public final class Model {
    private Model() {}
    static final Gson JSON = new GsonBuilder().disableHtmlEscaping().create();

    public enum Network { FCH, BCH }
    public enum Role { DEALER, VAULT, RECOVERY }
    public enum Kind { PAYMENT, DONATION, INTERNAL, REVIEW }
    public enum Coverage { STARTING, COMPLETE, INCOMPLETE, FORK }
    public record Head(long height, String hash) {
        public Head { require(height >= 0 && hex(hash), "Invalid checkpoint"); }
    }
    public record Tips(Head fch, Head bch) {
        public Tips { Objects.requireNonNull(fch); Objects.requireNonNull(bch); }
        public Head get(Network network) { return network == Network.FCH ? fch : bch; }
    }

    public record Side(String dealer, String vault, String recovery, long openingDealer,
                       long openingVault, long openingRecovery, int confirmations, long feeRate,
                       long minOutput, int exposureBps) {
        public Side {
            require(label(dealer) && label(vault) && label(recovery), "Missing watch address");
            require(openingDealer >= 0 && openingVault >= 0 && openingRecovery >= 0
                    && confirmations > 0, "Invalid side");
            require(feeRate > 0 && minOutput > 0 && exposureBps > 0 && exposureBps <= 10_000,
                    "Invalid published limits");
            fee(feeRate, 1, 2);
            Math.addExact(openingDealer, openingVault);
        }
        /**
         * A transaction's fee at the published rate: 10 bytes, 141 per compressed P2PKH Schnorr
         * input, 34 per P2PKH output and 75 for the settlement reference.
         */
        static long fee(long feeRate, int inputs, int outputs) {
            return Math.multiplyExact(feeRate, 10 + 141L * inputs + 34L * outputs + 75);
        }
        /** Charged on a refund: one input, the customer's output and the reference. */
        public long refundFee() { return fee(feeRate, 1, 1); }
        /** Charged on a payout: one input, the customer's output, change and the reference. */
        public long payoutFee() { return fee(feeRate, 1, 2); }
        String address(Role role) {
            return switch (role) {
                case DEALER -> dealer;
                case VAULT -> vault;
                case RECOVERY -> recovery;
            };
        }
        long opening(Role role) {
            return switch (role) {
                case DEALER -> openingDealer;
                case VAULT -> openingVault;
                case RECOVERY -> openingRecovery;
            };
        }
    }

    /** A fixed, operator-supplied revision for this observation run. No authority to sign. */
    public record Dealer(String sid, String owner, String swapHallId, String revision,
                         int swapBps, int hallBps, Side fch, Side bch) {
        public Dealer {
            require(hex(sid) && label(owner) && hex(swapHallId) && hex(revision), "Invalid service identity");
            require(swapBps >= 0 && hallBps >= 0 && (long)swapBps + hallBps < 10_000, "Invalid fees");
            Objects.requireNonNull(fch);
            Objects.requireNonNull(bch);
        }
        public Side side(Network network) { return network == Network.FCH ? fch : bch; }
    }

    public record Watch(Dealer dealer, Role role) {}
    public record Config(String hallId, List<String> allowedOwners, Tips start, List<Dealer> dealers) {
        public Config {
            allowedOwners = List.copyOf(allowedOwners);
            dealers = List.copyOf(dealers);
            Objects.requireNonNull(start);
            require(hex(hallId) && !dealers.isEmpty(), "Missing hall or dealers");
            Set<String> ids = new HashSet<>();
            Set<String> addresses = new HashSet<>();
            for (Dealer dealer : dealers) {
                require(hallId.equals(dealer.swapHallId) && allowedOwners.contains(dealer.owner),
                        "Hall or owner not approved");
                require(ids.add(dealer.sid), "Duplicate dealer");
                for (Network n : Network.values()) for (Role r : Role.values())
                    require(addresses.add(n + "|" + dealer.side(n).address(r)), "Overlapping watch address");
            }
        }
        public Map<String,Watch> watches(Network n) {
            Map<String,Watch> out = new TreeMap<>();
            for (Dealer dealer : dealers) for (Role r : Role.values())
                out.put(dealer.side(n).address(r), new Watch(dealer,r));
            return Collections.unmodifiableMap(out);
        }
        Dealer dealer(String sid) {
            return dealers.stream().filter(d -> d.sid.equals(sid)).findFirst().orElseThrow();
        }
    }

    /** Only watched inputs and outputs. The source must include BOTH sides, including spent credits. */
    public record Leg(int index, String address, long amount) {
        public Leg { require(index >= 0 && label(address) && amount > 0, "Invalid movement"); }
    }
    public record Movement(String txid, int position, List<Leg> inputs, List<Leg> outputs) {
        public Movement {
            require(hex(txid) && position >= 0, "Invalid transaction");
            inputs = sorted(inputs);
            outputs = sorted(outputs);
            require(!inputs.isEmpty() || !outputs.isEmpty(), "Empty movement");
        }
        private static List<Leg> sorted(List<Leg> legs) {
            List<Leg> sorted = legs.stream().sorted(Comparator.comparingInt(Leg::index)).toList();
            for (int i=1; i<sorted.size(); i++)
                require(sorted.get(i-1).index != sorted.get(i).index, "Repeated transaction leg");
            return sorted;
        }
    }
    public record Frame(Head block, String parent, long time, List<Movement> transactions) {
        public Frame {
            Objects.requireNonNull(block);
            require(hex(parent) && time > 0, "Invalid block");
            transactions = transactions.stream().sorted(Comparator.comparingInt(Movement::position)).toList();
            for (int i=1; i<transactions.size(); i++)
                require(transactions.get(i-1).position != transactions.get(i).position, "Duplicate position");
        }
    }
    public record Window(Head anchor, Head tip, List<Frame> frames) {
        public Window { frames = List.copyOf(frames); }
        public void verify(Head expected) {
            if (!expected.equals(anchor)) throw new Fork();
            Head at = expected;
            for (Frame frame : frames) {
                require(frame.block.height == Math.addExact(at.height, 1), "Missing block");
                if (!at.hash.equals(frame.parent)) throw new Fork();
                at = frame.block;
            }
            require(at.equals(tip), "Incomplete tip");
        }
    }
    @FunctionalInterface
    public interface Source {
        Window read(Head after, Set<String> addresses) throws Exception;
    }
    public static final class Fork extends IllegalStateException {
        public Fork() { super("Canonical checkpoint conflict"); }
    }
    static final class BlockConflict extends IllegalArgumentException {
        BlockConflict() { super("Conflicting provider block hashes"); }
    }

    public record Event(String id, String sid, Network network, String txid, int output, long amount,
                        Head block, long included, int position, long eligibleHeight, Kind kind,
                        String revision, long refundFee) {
        String marker(String action) {
            require(Set.of("pay", "hold", "refund").contains(action), "Unknown reference");
            return digest("MySwap/1|" + id + "|" + action);
        }
    }
    public record Entry(long sequence, long round, long eligibleTime, Event event) {}
    public record Round(long number, Tips previous, Tips current) {}
    public record Balance(long dealer, long vault, long recovery, long publicReserve) {}
    public record Status(Coverage coverage, Tips tips, long checkedAt, boolean tradingEnabled) {}
    public record Listing(Dealer service, Balance fch, Balance bch, boolean available) {}
    public record Payment(Event event, String status, long sequence, long round,
                          String payReference, String holdReference, String refundReference) {}
    public record Page(Status status, List<Entry> entries, List<Round> rounds, long nextAfter, boolean hasMore) {}

    static boolean hex(String s) { return s != null && s.matches("[0-9a-f]{64}"); }
    private static boolean label(String s) { return s != null && !s.isBlank() && s.length() <= 256; }
    static void require(boolean ok, String message) {
        if (!ok) throw new IllegalArgumentException(message);
    }
    /**
     * The settlement reference's output script: OP_RETURN pushing the digest's 64 lowercase hex
     * characters as text (6a40...). Text since 2026-12-23, the form Safe writes.
     */
    static String referenceScript(String digest) {
        require(digest!=null && digest.matches("[0-9a-f]{64}"),"Invalid settlement reference");
        return "6a40"+HexFormat.of().formatHex(digest.getBytes(StandardCharsets.US_ASCII));
    }

    static String digest(String data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(data.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
}
