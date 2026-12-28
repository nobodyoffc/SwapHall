package org.freecash.swaphall;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.freecash.swaphall.Model.*;
import static org.junit.jupiter.api.Assertions.*;

class LedgerTest {
    @TempDir Path dir;
    static final Path EXAMPLES = Path.of("examples");
    static Config config() throws IOException {
        return JSON.fromJson(Files.readString(EXAMPLES.resolve("hall.json")),Config.class);
    }
    static Source fch(Config c) { return new FileSource(EXAMPLES.resolve("fch.json"),c.start().fch()); }
    static Source bch(Config c) { return new FileSource(EXAMPLES.resolve("bch.json"),c.start().bch()); }
    static Status scan(Ledger db) throws Exception {
        return new HallScanner(db,fch(db.config()),bch(db.config())).scan();
    }

    @Test void balancesOrderReferencesAndResumeWithoutPhoneOrHint() throws Exception {
        Config c = config();
        Path file = dir.resolve("hall.db");
        String sid = c.dealers().get(0).sid();
        String fchId = "eccc5e222a07971e246d3581b0b99cb8442085a14e06d85ee0e5f3641811fb60";
        try (Ledger db = new Ledger(file,c)) {
            assertEquals(Coverage.COMPLETE,scan(db).coverage());
            assertEquals(Coverage.COMPLETE,scan(db).coverage());
            Listing listing = db.listings().get(0);
            assertFalse(listing.available());
            assertEquals(10_100_249_999_000L,listing.fch().publicReserve());
            assertEquals(1_010_000_000L,listing.bch().publicReserve());
            assertEquals(1_010_000_000_000L,listing.fch().dealer());
            Page history = db.page(sid,0,100,false);
            assertEquals(3,history.entries().size());
            assertEquals(Kind.DONATION,history.entries().get(2).event().kind());
            assertEquals(c.start(),history.rounds().get(0).previous());
            assertEquals(db.status().tips(),history.rounds().get(0).current());
            Page first = db.page(sid,0,1,true);
            assertEquals(Network.BCH,first.entries().get(0).event().network());
            assertTrue(first.hasMore());
            assertEquals(1,first.nextAfter());
            Payment payment = db.payments(Network.FCH,fchId).get(0);
            assertEquals("OBSERVED",payment.status());
            // Independent MySwap/1 wallet reference vector, selector zero.
            assertEquals("c55c72ee1b5f9658a043623b577e149e2b69e4ebc5551e41b6b8cd0fab3d6ed1",payment.payReference());
            assertEquals("8169f5f2e677241aa88328c95a5dd108f7969fff0d70caf9900ef15b48c42dc9",payment.refundReference());
            assertEquals("b3f0f42ebf9ad5e97ffcc5565bca2642870df3bff191f0b2c58ad4bbba40ea21",payment.holdReference());
            List<Payment> internal = db.payments(Network.FCH,"d".repeat(64));
            assertEquals(2,internal.size());
            assertTrue(internal.stream().allMatch(p -> p.event().kind()==Kind.INTERNAL
                    && p.status().equals("CONFIRMING") && p.payReference()==null));
        }
        try (Ledger db = new Ledger(file,c)) {
            assertEquals(Coverage.STARTING,db.status().coverage());
            assertThrows(IllegalStateException.class,()->db.page(sid,1,10,true));
            scan(db);
            Page next = db.page(sid,1,1,true);
            assertEquals(fchId,next.entries().get(0).event().txid());
            assertFalse(next.hasMore());
            assertEquals(2,next.nextAfter());
            assertTrue(db.page(sid,2,20,true).entries().isEmpty());
            assertEquals(3,db.page(sid,0,100,false).entries().size());
            assertEquals(10_100_249_999_000L,db.listings().get(0).fch().publicReserve());
        }
    }

    @Test void secondChainAccountingErrorRollsBackFirstAndRetryAppliesOnce() throws Exception {
        Config c = config();
        try (Ledger db = new Ledger(dir.resolve("db"),c)) {
            List<Listing> initial = db.listings();
            Source broken = (after,addresses) -> {
                Head h = new Head(200,digest("next"));
                Movement bad = new Movement(digest("overspend"),0,List.of(
                        new Leg(0,c.dealers().get(0).bch().dealer(),500_000_000L)),List.of());
                return new Window(after,h,List.of(new Frame(h,after.hash(),1234,List.of(bad))));
            };
            Status status = new HallScanner(db,fch(c),broken).scan();
            assertEquals(Coverage.INCOMPLETE,status.coverage());
            assertEquals(c.start(),status.tips());
            assertEquals(initial,db.listings());
            assertTrue(db.page(c.dealers().get(0).sid(),0,5,false).entries().isEmpty());
            assertEquals(Coverage.COMPLETE,scan(db).coverage());
            assertEquals(2,db.page(c.dealers().get(0).sid(),0,10,true).entries().size());
        }
    }

    @Test void whitelistHallAndAddressSeparationAreEnforcedAndBoundToDb() throws Exception {
        Config c = config();
        assertThrows(IllegalArgumentException.class,()->new Config(c.hallId(),List.of(),c.start(),c.dealers()));
        assertThrows(IllegalArgumentException.class,()->new Config(digest("another"),c.allowedOwners(),c.start(),c.dealers()));
        Dealer first = c.dealers().get(0);
        Dealer copy = new Dealer(digest("second"),first.owner(),first.swapHallId(),first.revision(),0,0,first.fch(),first.bch());
        assertThrows(IllegalArgumentException.class,()->new Config(c.hallId(),c.allowedOwners(),c.start(),List.of(first,copy)));
        Path file = dir.resolve("db");
        try (Ledger db = new Ledger(file,c)) { scan(db); }
        Config changed = new Config(c.hallId(),List.of(first.owner(),"another"),c.start(),c.dealers());
        assertThrows(IllegalArgumentException.class,()->new Ledger(file,changed));
    }

    /** The example dealer after a key change: a new dealer address, the old one kept as previous, swept at block 102. */
    static Config replaced(Config c) {
        Dealer d = c.dealers().get(0);
        String fid = core.crypto.KeyTools.hash160ToFchAddr(java.util.HexFormat.of().parseHex(digest("new dealer key").substring(0,40)));
        String cash = core.crypto.KeyTools.hash160ToBchBech32Addr(java.util.HexFormat.of().parseHex(digest("new dealer key").substring(0,40)));
        Side f = d.fch(), b = d.bch();
        Side fch = new Side(fid,f.vault(),f.recovery(),0,f.openingVault(),f.openingRecovery(),f.confirmations(),
                f.feeRate(),f.minOutput(),f.exposureBps(),List.of(new Previous(f.dealer(),f.openingDealer(),102)));
        Side bch = new Side(cash,b.vault(),b.recovery(),0,b.openingVault(),b.openingRecovery(),b.confirmations(),
                b.feeRate(),b.minOutput(),b.exposureBps(),List.of(new Previous(b.dealer(),b.openingDealer(),102)));
        Dealer moved = new Dealer(d.sid(),d.owner(),d.swapHallId(),d.revision(),d.swapBps(),d.hallBps(),fch,bch);
        return new Config(c.hallId(),c.allowedOwners(),c.start(),List.of(moved));
    }

    @Test void aPreviousDealerAddressKeepsItsOrdersAndSendsLaterPaymentsToReview() throws Exception {
        Config before = config();
        Config c = replaced(before);
        Dealer dealer = c.dealers().get(0);
        String old = before.dealers().get(0).fch().dealer();
        String now = dealer.fch().dealer();
        assertFalse(JSON.toJson(before).contains("previous"),"A configuration without previous addresses binds as before");
        Source moves = (start,addresses) -> {
            assertTrue(addresses.containsAll(Set.of(old,now)));
            Head a = new Head(100,digest("a")), b = new Head(101,digest("b")), sw = new Head(102,digest("sweep")),
                    d = new Head(103,digest("d"));
            Movement order = new Movement(digest("order"),1,List.of(),List.of(new Leg(0,old,700)));
            Movement sweep = new Movement(digest("sweep tx"),1,List.of(new Leg(0,old,700)),
                    List.of(new Leg(0,dealer.fch().vault(),600)));
            Movement same = new Movement(digest("same block"),2,List.of(),List.of(new Leg(0,old,900)));
            Movement late = new Movement(digest("late"),1,List.of(),List.of(new Leg(0,old,800)));
            Movement fresh = new Movement(digest("fresh"),2,List.of(),List.of(new Leg(0,now,500)));
            return new Window(start,d,List.of(new Frame(a,start.hash(),100,List.of(order)),
                    new Frame(b,a.hash(),200,List.of()),new Frame(sw,b.hash(),300,List.of(sweep,same)),
                    new Frame(d,sw.hash(),400,List.of(late,fresh))));
        };
        try (Ledger db = new Ledger(dir.resolve("db"),c)) {
            assertEquals(Coverage.COMPLETE,new HallScanner(db,moves,(h,a)->new Window(h,h,List.of())).scan().coverage());
            assertEquals(Kind.PAYMENT,db.payments(Network.FCH,digest("order")).get(0).event().kind());
            assertEquals(Kind.INTERNAL,db.payments(Network.FCH,digest("sweep tx")).get(0).event().kind());
            assertEquals(Kind.REVIEW,db.payments(Network.FCH,digest("same block")).get(0).event().kind());
            assertEquals(Kind.REVIEW,db.payments(Network.FCH,digest("late")).get(0).event().kind());
            assertEquals(Kind.PAYMENT,db.payments(Network.FCH,digest("fresh")).get(0).event().kind());
            // The reserve counts only the current dealer address and the vault.
            Balance fch = db.listings().get(0).fch();
            assertEquals(500,fch.dealer());
            assertEquals(before.dealers().get(0).fch().openingVault()+600,fch.vault());
        }
        // An earlier address may not overlap a current one. (Pairing is checked in RelayTest: these are fictional.)
        Side f = dealer.fch();
        assertThrows(IllegalArgumentException.class,()->new Config(c.hallId(),c.allowedOwners(),c.start(),List.of(
                new Dealer(dealer.sid(),dealer.owner(),dealer.swapHallId(),dealer.revision(),0,0,
                        new Side(f.dealer(),f.vault(),f.recovery(),0,0,0,1,1,546,2000,List.of(new Previous(f.vault(),0,103))),
                        dealer.bch()))));
    }

    @Test void anInputFromTheDealerMakesEveryOutputInternal() throws Exception {
        // A transaction mixing a dealer coin with an outside payer's coin needs the dealer's key.
        // The source reports only watched legs, so it is a dealer transfer: no order, no swap.
        Config c = config();
        Dealer dealer = c.dealers().get(0);
        Side side = dealer.fch();
        Source mixed = (start,addresses) -> {
            Head a = new Head(100,digest("a")), b = new Head(101,digest("b"));
            Movement tx = new Movement(digest("mixed keys"),1,List.of(new Leg(0,side.dealer(),70)),
                    List.of(new Leg(0,side.dealer(),500)));
            return new Window(start,b,List.of(new Frame(a,start.hash(),100,List.of(tx)),
                    new Frame(b,a.hash(),200,List.of())));
        };
        try (Ledger db = new Ledger(dir.resolve("db"),c)) {
            assertEquals(Coverage.COMPLETE,new HallScanner(db,mixed,(h,a)->new Window(h,h,List.of())).scan().coverage());
            assertEquals(Kind.INTERNAL,db.payments(Network.FCH,digest("mixed keys")).get(0).event().kind());
            assertTrue(db.page(dealer.sid(),0,10,true).entries().isEmpty());
        }
    }

    @Test void multipleOutputsAndRecoveryStayOutsideOrders() throws Exception {
        Config c = config();
        Dealer dealer = c.dealers().get(0);
        Side side = dealer.fch();
        Source mixed = (start,addresses) -> {
            Head a = new Head(100,digest("a")), b = new Head(101,digest("b"));
            List<Leg> outs = List.of(new Leg(1,side.dealer(),120),new Leg(0,side.dealer(),50),
                    new Leg(2,side.recovery(),90));
            return new Window(start,b,List.of(new Frame(a,start.hash(),100,List.of(
                    new Movement(digest("m"),1,List.of(),outs))),new Frame(b,a.hash(),200,List.of())));
        };
        try (Ledger db = new Ledger(dir.resolve("db"),c)) {
            assertEquals(Coverage.COMPLETE,new HallScanner(db,mixed,(h,a)->new Window(h,h,List.of())).scan().coverage());
            assertEquals(90,db.listings().get(0).fch().recovery());
            assertEquals(10_000_000_000_170L,db.listings().get(0).fch().publicReserve());
            assertTrue(db.page(dealer.sid(),0,10,true).entries().isEmpty());
            assertEquals(3,db.payments(Network.FCH,digest("m")).size());
            assertTrue(db.payments(Network.FCH,digest("m")).stream().allMatch(p -> p.event().kind()==Kind.REVIEW));
        }
    }

    @Test void missingFrameAndForkKeepEarlierEvidenceAcrossRestarts() throws Exception {
        Config c = config();
        String sid = c.dealers().get(0).sid();
        Path file = dir.resolve("db");
        try (Ledger db = new Ledger(file,c)) {
            Status saved = scan(db);
            Source missing = (after,addresses)->new Window(after,new Head(205,digest("missing")),List.of());
            Status status = new HallScanner(db,fch(c),missing).scan();
            assertEquals(Coverage.INCOMPLETE,status.coverage());
            assertEquals(saved.tips(),status.tips());
            assertThrows(IllegalStateException.class,()->db.page(sid,0,10,true));
            assertEquals(Coverage.COMPLETE,scan(db).coverage());
            Source changed = (after,addresses)->new Window(new Head(after.height(),digest("fork")),after,List.of());
            assertEquals(Coverage.FORK,new HallScanner(db,changed,bch(c)).scan().coverage());
        }
        try (Ledger db = new Ledger(file,c)) {
            assertEquals(Coverage.FORK,scan(db).coverage());
            assertEquals(3,db.page(sid,0,10,false).entries().size());
            assertThrows(IllegalStateException.class,()->db.page(sid,0,10,true));
        }
    }
}
