package org.freecash.swaphall;

import data.apipData.Fcdsl;
import data.fchData.Block;
import data.fchData.Cash;
import fapi.FapiCode;
import fapi.client.FapiClient;
import fapi.message.FapiResponse;

import org.junit.jupiter.api.Test;
import java.util.*;
import static org.freecash.swaphall.Model.*;
import static org.junit.jupiter.api.Assertions.*;

class LiveCheckTest {
    static class Peer extends FapiClient {
        long amount = 999L;
        boolean counted;
        int calls;
        Peer(String name) { super(null,name,digest(name)); }

        @Override public FapiResponse query(String api, Fcdsl q) {
            assertEquals("base.search",api);
            calls++;
            if (q.getEntity().equals("cash")) {
                Cash credit = new Cash();
                credit.setId(digest("cash"));
                credit.setOwner("public"); credit.setLockScript("0011");
                credit.setBirthHeight(12L); credit.setBirthBlockId(digest("block"));
                credit.setBirthTxId(digest("tx")); credit.setBirthIndex(2);
                credit.setBirthTxIndex(1); credit.setValue(amount);
                return FapiResponse.success("test",List.of(credit),1L,1L,null);
            }
            assertEquals("block",q.getEntity());
            if (q.getQuery()!=null && q.getQuery().getRange().getLt()!=null) {
                FapiResponse r = FapiResponse.error("empty",FapiCode.NOT_FOUND);
                if (counted) {r.setGot(0L); r.setTotal(0L);}
                return r;
            }
            Block b = new Block();
            b.setId(digest("block")); b.setHeight(12L);
            return FapiResponse.success("test",List.of(b),1L,1L,null);
        }
    }
    @Test void comparesBothFapiCreditsAndReportsLegacyNotFoundSeparately() {
        Peer a = new Peer("a"), b = new Peer("b");
        a.counted=true;
        var result=FchCheck.compare(new FchCheck("a",a),new FchCheck("b",b));
        assertEquals(4,a.calls);
        assertEquals(4,b.calls);
        assertEquals("COUNTED_EMPTY",result.first().emptySearch());
        assertEquals("UNVERIFIED_NOT_FOUND",result.second().emptySearch());
        assertEquals(999,result.credit().amount());
        b.amount++;
        assertThrows(IllegalArgumentException.class,()->FchCheck.compare(new FchCheck("a",a),new FchCheck("b",b)));
        assertThrows(IllegalArgumentException.class,()->FchCheck.compare(new FchCheck("a",a),new FchCheck("alias",a)));
    }

    @Test void bchComparesExactAmountsIndexesAndScriptsAcrossProviders() throws Exception {
        var replies=new HistoryTest.BchReplies();
        var check=BchCheck.compare(replies);
        assertEquals(6,check.httpRequests());
        assertEquals(List.of("BCHBlockExplorer","ActorForth"),check.providers());
        assertEquals(Map.of("BCHBlockExplorer",3,"ActorForth",3),check.requestCounts());
        assertEquals(10,check.totalUnits());
        assertEquals(0,replies.backup);
        var output=replies.history.getAsJsonArray("txs").get(0).getAsJsonArray().get(0).getAsJsonObject()
                .getAsJsonArray("vout").get(0).getAsJsonObject();
        output.addProperty("value",0.00000009);
        assertThrows(IllegalArgumentException.class,()->BchCheck.compare(replies));
        output.addProperty("value",0.00000010);
        output.getAsJsonObject("scriptPubKey").addProperty("hex","1235");
        assertThrows(IllegalArgumentException.class,()->BchCheck.compare(replies));
        output.getAsJsonObject("scriptPubKey").addProperty("hex",HistoryTest.script);
        output.addProperty("n",1);
        assertThrows(IllegalArgumentException.class,()->BchCheck.compare(replies));
        var node=replies.read(BchCheck.ACTOR+"blockchain/getBlockchainInfo");
        node.addProperty("bestblockhash",digest("fork"));
        assertThrows(IllegalArgumentException.class,()->BchCheck.compare(url->
                url.endsWith("getBlockchainInfo")?node:replies.read(url)));
        assertEquals(0,replies.backup);
    }

    @Test void bchCheckRestartsWithBackupOnlyForOutages() throws Exception {
        for (String lost:List.of(BchCheck.BOOK,BchCheck.ACTOR,BchCheck.BOOK+"tx/")) {
            var replies=new HistoryTest.BchReplies();
            replies.offline=lost;
            var check=BchCheck.compare(replies);
            assertEquals(10,check.totalUnits());
            assertTrue(check.providers().contains("Blockchair"));
            assertEquals(3,check.requestCounts().get("Blockchair"));
            assertEquals(check.httpRequests(),check.requestCounts().values().stream().mapToInt(n->n).sum());
            assertEquals(3,replies.backup);
        }
    }
}
