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

    /** FCH and the other coin of a pair. */
    public enum Network {
        FCH, BCH, DOGE;
        String key() { return name().toLowerCase(Locale.ROOT); }
        /** The largest signed P2PKH input: a 65-byte Schnorr signature, or on DOGE a 72-byte ECDSA one. */
        int inputBytes() { return this == DOGE ? 148 : 141; }
    }
    public enum Role { DEALER, VAULT, RECOVERY }
    public enum Kind { PAYMENT, DONATION, INTERNAL, REVIEW }
    public enum Coverage { STARTING, COMPLETE, INCOMPLETE, FORK }
    public record Head(long height, String hash) {
        public Head { require(height >= 0 && hex(hash), "Invalid checkpoint"); }
    }
    /** One pair's two chains: FCH, and either BCH or DOGE. The other one is null and never written. */
    public record Tips(Head fch, Head bch, Head doge) {
        public Tips {
            Objects.requireNonNull(fch);
            require((bch == null) != (doge == null), "One pair has exactly two chains");
        }
        public Tips(Head fch, Head bch) { this(fch, bch, null); }
        static Tips of(Head fch, Network quote, Head other) {
            require(quote != Network.FCH, "Invalid pair");
            return quote == Network.BCH ? new Tips(fch, other, null) : new Tips(fch, null, other);
        }
        /** The coin paired with FCH. */
        public Network quote() { return bch != null ? Network.BCH : Network.DOGE; }
        public Head get(Network network) {
            Head h = switch (network) { case FCH -> fch; case BCH -> bch; case DOGE -> doge; };
            require(h != null, "Not a chain of this pair");
            return h;
        }
        Tips with(Network network, Head head) {
            return network == Network.FCH ? of(head, quote(), get(quote())) : of(fch, network, head);
        }
    }

    /**
     * A dealer address this side used before a dealer key change (a lost phone replaced), kept
     * watched so the old key's history stays visible. Payments to it in blocks before
     * {@code sweptAt}, the block of its final sweep to the vault, are the old key's orders, which
     * the new key settles; payments from that block on are late, refunded by hand, so the hall
     * lists them for review. The hall never relays a transaction the old key signs.
     */
    public record Previous(String dealer, long openingDealer, long sweptAt) {
        public Previous {
            require(label(dealer) && openingDealer >= 0 && sweptAt > 0, "Invalid previous dealer address");
        }
    }

    public record Side(String dealer, String vault, String recovery, long openingDealer,
                       long openingVault, long openingRecovery, int confirmations, long feeRate,
                       long minOutput, int exposureBps, List<Previous> previous, Long start) {
        /** {@code start}: the block after which payments are swaps, as the dealer publishes it (FBSP1V5); null without one. */
        public Side(String dealer, String vault, String recovery, long openingDealer, long openingVault,
                    long openingRecovery, int confirmations, long feeRate, long minOutput, int exposureBps, List<Previous> previous) {
            this(dealer, vault, recovery, openingDealer, openingVault, openingRecovery, confirmations, feeRate,
                    minOutput, exposureBps, previous, null);
        }
        public Side(String dealer, String vault, String recovery, long openingDealer, long openingVault,
                    long openingRecovery, int confirmations, long feeRate, long minOutput, int exposureBps) {
            this(dealer, vault, recovery, openingDealer, openingVault, openingRecovery, confirmations, feeRate,
                    minOutput, exposureBps, null);
        }
        public Side {
            // Kept null when empty, so a configuration without previous addresses binds as before.
            previous = previous == null || previous.isEmpty() ? null : List.copyOf(previous);
            require(label(dealer) && label(vault) && label(recovery), "Missing watch address");
            require(openingDealer >= 0 && openingVault >= 0 && openingRecovery >= 0
                    && confirmations > 0, "Invalid side");
            require(feeRate > 0 && minOutput > 0 && exposureBps > 0 && exposureBps <= 10_000,
                    "Invalid published limits");
            require(start == null || start > 0, "Invalid start height");
            fee(Network.DOGE, feeRate, 1, 2); // The largest charge must fit.
            Math.addExact(openingDealer, openingVault);
        }
        /**
         * A transaction's fee at the published rate: 10 bytes, the chain's largest compressed P2PKH
         * input, 34 per P2PKH output and 75 for the settlement reference.
         */
        static long fee(Network n, long feeRate, int inputs, int outputs) {
            return Math.multiplyExact(feeRate, 10 + (long)n.inputBytes() * inputs + 34L * outputs + 75);
        }
        /** Charged on a refund: one input, the customer's output and the reference. */
        public long refundFee(Network n) { return fee(n, feeRate, 1, 1); }
        /** Charged on a payout: one input, the customer's output, change and the reference. */
        public long payoutFee(Network n) { return fee(n, feeRate, 1, 2); }
        /** Whether a block is at or before the published start: its payments are the owner's funding. */
        boolean beforeStart(long height) { return start != null && height <= start; }
        /** Earlier dealer addresses, oldest first. */
        public List<Previous> previousDealers() { return previous == null ? List.of() : previous; }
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
                         int swapBps, int hallBps, Side fch, Side bch, Side doge) {
        public Dealer(String sid, String owner, String swapHallId, String revision, int swapBps, int hallBps,
                      Side fch, Side bch) {
            this(sid, owner, swapHallId, revision, swapBps, hallBps, fch, bch, null);
        }
        public Dealer {
            require(hex(sid) && label(owner) && hex(swapHallId) && hex(revision), "Invalid service identity");
            require(swapBps >= 0 && hallBps >= 0 && (long)swapBps + hallBps < 10_000, "Invalid fees");
            Objects.requireNonNull(fch);
            require((bch == null) != (doge == null), "One pair has exactly two sides");
            require((fch.start() == null) == ((bch != null ? bch : doge).start() == null), "A start needs both chains");
        }
        public Network quote() { return bch != null ? Network.BCH : Network.DOGE; }
        public Side side(Network network) {
            Side s = switch (network) { case FCH -> fch; case BCH -> bch; case DOGE -> doge; };
            require(s != null, "Not a chain of this pair");
            return s;
        }
    }

    /** A watched address: its role, its balance at the start, and for an earlier dealer address the block of its sweep. */
    public record Watch(Dealer dealer, Role role, long opening, long sweptAt) {
        boolean afterSweep(long height) { return height >= sweptAt; }
    }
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
                require(dealer.quote() == start.quote(), "Dealer of another pair");
                for (Network n : List.of(Network.FCH, start.quote())) {
                    for (Role r : Role.values())
                        require(addresses.add(n + "|" + dealer.side(n).address(r)), "Overlapping watch address");
                    for (Previous p : dealer.side(n).previousDealers())
                        require(addresses.add(n + "|" + p.dealer()), "Overlapping watch address");
                }
            }
        }
        /** The coin paired with FCH. One observation covers one pair. */
        public Network quote() { return start.quote(); }
        public List<Network> networks() { return List.of(Network.FCH, quote()); }
        /** The pair's name in calls, such as FCH/DOGE. */
        public String pair() { return "FCH/" + quote(); }
        public Map<String,Watch> watches(Network n) {
            Map<String,Watch> out = new TreeMap<>();
            for (Dealer dealer : dealers) {
                Side side = dealer.side(n);
                for (Role r : Role.values())
                    out.put(side.address(r), new Watch(dealer, r, side.opening(r), Long.MAX_VALUE));
                for (Previous p : side.previousDealers())
                    out.put(p.dealer(), new Watch(dealer, Role.DEALER, p.openingDealer(), p.sweptAt()));
            }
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
    /**
     * {@code print} is set on DOGE only, where a miner can mine a payment under another ID: it names the
     * payment by the coins it spends and the outputs it pays. See {@link RawTx#print}.
     */
    public record Movement(String txid, int position, List<Leg> inputs, List<Leg> outputs, String print) {
        public Movement(String txid, int position, List<Leg> inputs, List<Leg> outputs) {
            this(txid, position, inputs, outputs, null);
        }
        public Movement {
            require(print == null || hex(print), "Invalid payment print");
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
        /** The same payment under the ID it was first mined with. */
        Event named(String first) {
            return new Event(sid + "|" + network + "|" + first + "|" + output, sid, network, first, output, amount, block,
                    included, position, eligibleHeight, kind, revision, refundFee);
        }
        String marker(String action) {
            require(Set.of("pay", "hold", "refund").contains(action), "Unknown reference");
            return digest("MySwap/1|" + id + "|" + action);
        }
    }
    public record Entry(long sequence, long round, long eligibleTime, Event event) {}
    public record Round(long number, Tips previous, Tips current) {}
    public record Balance(long dealer, long vault, long recovery, long publicReserve) {}
    public record Status(Coverage coverage, Tips tips, long checkedAt, boolean tradingEnabled) {}
    public record Listing(Dealer service, Balance fch, Balance bch, boolean available, Balance doge) {
        public Balance side(Network n) { return switch (n) { case FCH -> fch; case BCH -> bch; case DOGE -> doge; }; }
    }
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
