package org.freecash.swaphall;

import constants.FieldNames;
import data.apipData.Fcdsl;
import data.fchData.Block;
import data.fchData.Cash;
import fapi.FapiCode;
import fapi.chain.ChainUnavailableException;
import fapi.client.FapiClient;
import fapi.message.FapiResponse;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.freecash.swaphall.Model.*;

class FapiSourceTest {
    private final Head first = new Head(40,digest("40"));
    private static Block header(long h) {
        Block b = new Block();
        b.setHeight(h); b.setId(digest(""+h)); b.setTime(100+h); b.setPreId(digest(""+(h-1)));
        return b;
    }
    private static Cash spent() {
        Cash c = new Cash();
        c.setValid(false);
        c.setId(digest("cash"));
        c.setBirthBlockId(digest("41")); c.setBirthTxId(digest("birth")); c.setBirthHeight(41L);
        c.setBirthIndex(2); c.setBirthTxIndex(3);
        c.setSpendBlockId(digest("42")); c.setSpendTxId(digest("spend")); c.setSpendHeight(42L);
        c.setSpendIndex(0); c.setSpendTxIndex(1);
        c.setValue(1234L); c.setOwner("dealer");
        return c;
    }
    private static FapiResponse reply(Object item, long total, String cursor) {
        FapiResponse r = FapiResponse.success("test",List.of(item));
        r.setTotal(total); r.setGot(1L);
        if (cursor != null) r.setLast(List.of(cursor));
        return r;
    }
    private static class Fake extends FapiClient {
        int calls;
        boolean missing, repeat, broken, notFound;
        Long emptyTotal;
        Fake() { super(null,"fixture","fixture"); }
        @Override public FapiResponse query(String api,Fcdsl q) {
            assertEquals("base.search",api);
            calls++;
            if (q.getQuery() == null) return reply(header(42),1,null);
            var range = q.getQuery().getRange();
            assertEquals("42",range.getLte());
            if ("block".equals(q.getEntity())) {
                if ("41".equals(range.getGt())) return reply(header(42),1,null);
                assertEquals("39",range.getGt());
                if (q.getAfter()==null) return reply(header(40),3,"40");
                if ("40".equals(q.getAfter().get(0))) return reply(header(41),3,repeat ? "40" : "41");
                return reply(header(42),3,null);
            }
            assertEquals("cash",q.getEntity());
            assertEquals("40",range.getGt());
            assertArrayEquals(new String[]{"dealer"},q.getQuery().getTerms().getValues());
            assertNull(q.getFilter(),"Spent credits must not be filtered out");
            if (broken) return null;
            if (notFound) {
                FapiResponse r = new FapiResponse();
                r.setCode(FapiCode.NOT_FOUND);
                if (emptyTotal != null) { r.setGot(0L); r.setTotal(emptyTotal); }
                return r;
            }
            if (FieldNames.BIRTH_HEIGHT.equals(range.getFields()[0])) return reply(spent(),missing ? 2 : 1,null);
            assertEquals(FieldNames.SPEND_HEIGHT,range.getFields()[0]);
            return reply(spent(),1,null);
        }
    }
    @Test void allPagesBothDirectionsIncludingSpentOutput() {
        Fake fake = new Fake();
        Window window = new FapiSource(() -> fake,1,null).read(first,Set.of("dealer"));
        window.verify(first);
        assertEquals(7,fake.calls);
        assertEquals(new Leg(2,"dealer",1234),window.frames().get(0).transactions().get(0).outputs().get(0));
        assertEquals(new Leg(0,"dealer",1234),window.frames().get(1).transactions().get(0).inputs().get(0));
    }
    @Test void badPagesAndUnavailableSessionsNeverMeanNoPayment() {
        Fake fake = new Fake();
        FapiSource source = new FapiSource(() -> fake,1,null);
        fake.missing = true;
        assertThrows(IllegalArgumentException.class,()->source.read(first,Set.of("dealer")));
        fake.missing = false;
        fake.repeat = true;
        assertThrows(IllegalArgumentException.class,()->source.read(first,Set.of("dealer")));
        fake.repeat = false;
        fake.broken = true;
        assertThrows(ChainUnavailableException.class,()->source.read(first,Set.of("dealer")));
        assertThrows(ChainUnavailableException.class,()->new FapiSource(()->null).read(first,Set.of("dealer")));
    }
    @Test void existingHeightIsRecheckedAndConflictingHashStopsScan() {
        var source = new FapiSource(Fake::new);
        assertThrows(Fork.class,()->source.read(new Head(42,digest("fork")),Set.of("dealer")));
        assertTrue(source.read(new Head(42,digest("42")),Set.of("dealer")).frames().isEmpty());
    }
    @Test void notFoundNeedsIndependentConfirmationOfTheSameWindow() {
        Fake fake = new Fake();
        fake.notFound = true;
        var unverified = new FapiSource(()->fake);
        assertThrows(ChainUnavailableException.class,()->unverified.read(first,Set.of("dealer")));
        var conflict = new FapiSource(()->fake,new FapiSource(Fake::new));
        assertThrows(ChainUnavailableException.class,()->conflict.read(first,Set.of("dealer")));
        Head h41 = new Head(41,digest("41")), h42 = new Head(42,digest("42"));
        Window empty = new Window(first,h42,List.of(new Frame(h41,first.hash(),141,List.of()),
                new Frame(h42,h41.hash(),142,List.of())));
        var checked = new FapiSource(()->fake,(after,addresses)->empty);
        assertEquals(empty,checked.read(first,Set.of("dealer")));
        fake.emptyTotal = 0L;
        assertEquals(empty,unverified.read(first,Set.of("dealer")));
        fake.emptyTotal = 1L;
        assertThrows(IllegalArgumentException.class,()->checked.read(first,Set.of("dealer")));
    }
}
