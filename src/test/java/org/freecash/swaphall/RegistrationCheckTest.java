package org.freecash.swaphall;

import core.crypto.KeyTools;
import data.fchData.Freer;
import data.feipData.Service;
import org.junit.jupiter.api.Test;
import java.util.*;

import static org.freecash.swaphall.Model.*;
import static org.freecash.swaphall.RegistrationCheck.*;
import static org.junit.jupiter.api.Assertions.*;

class RegistrationCheckTest {
    @Test void currentFieldsRequireOwnerMasterLinkedHallKeysDidAndExactRefundStrings() throws Exception {
        Dealer demo = LedgerTest.config().dealers().get(0);
        String dealer = "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798";
        String vault = "02c6047f9441ed7d6d3045406e95c07cd85c778e4b8cef3ca7abac09b95c709ee5";
        String recovery = "02f9308a019258c31049344f85f89d5229b531c845836f99b08601f113bce036f9";
        Side side = new Side(KeyTools.pubkeyToFchAddr(dealer),KeyTools.pubkeyToFchAddr(vault),
                KeyTools.pubkeyToFchAddr(recovery),0,0,0,30, 1, 546,2000);
        Side bitcoinCash=new Side(KeyTools.pubkeyToBchBesh32Addr(dealer),KeyTools.pubkeyToBchBesh32Addr(vault),
                KeyTools.pubkeyToBchBesh32Addr(recovery),0,0,0,10, 1, 546,2000);
        Dealer d = new Dealer(demo.sid(),demo.owner(),demo.swapHallId(),demo.revision(),20,5,side,bitcoinCash);
        String did = digest("draft");
        Service s = new Service();
        s.setOwner(d.owner()); s.setDealer(side.dealer()); s.setDealerPubkey(dealer);
        s.setId(d.sid()); s.setActive(true); s.setClosed(false);
        s.setType("SWAP_DEALER@No1_NrC7"); s.setServices(List.of(d.swapHallId()));
        Map<String,Object> params = new HashMap<>(Map.of("swapHallId",d.swapHallId(),"protocolDids",List.of(did),
                "vaultPubkey",vault,"recoveryPubkey",recovery,
                "limits",Map.of("FCH",limits("30","1"),"BCH",limits("10","1"))));
        s.setParams(params);
        Freer f = new Freer();
        f.setId(side.dealer()); f.setMaster(d.owner());
        assertEquals(Result.CURRENT_FIELDS_MATCH,compare(d,did,s,f));
        Side swapped=new Side(bitcoinCash.dealer(),bitcoinCash.recovery(),bitcoinCash.vault(),0,0,0,10, 1, 546,2000);
        assertEquals(Result.MISMATCH,compare(new Dealer(d.sid(),d.owner(),d.swapHallId(),d.revision(),
                20,5,side,swapped),did,s,f));
        assertEquals(Result.MISSING,compare(d,did,s,null));
        assertEquals(Result.MISMATCH,compare(d,digest("other"),s,f));
        f.setMaster("another");
        assertEquals(Result.MISMATCH,compare(d,did,s,f));
        f.setMaster(d.owner());
        // A published start must be the watched one, on both chains, under FBSP1V5.
        params.put("start",Map.of("FCH","100","BCH","200"));
        assertEquals(Result.MISMATCH,compare(d,did,s,f));
        Side fs=new Side(side.dealer(),side.vault(),side.recovery(),0,0,0,30,1,546,2000,null,100L),
                bs=new Side(bitcoinCash.dealer(),bitcoinCash.vault(),bitcoinCash.recovery(),0,0,0,10,1,546,2000,null,200L);
        Dealer started=new Dealer(d.sid(),d.owner(),d.swapHallId(),d.revision(),20,5,fs,bs);
        assertEquals(Result.MISMATCH,compare(started,did,s,f));
        params.put("protocolDids",List.of(did,Setup.DEALER_V5_DID));
        assertEquals(Result.CURRENT_FIELDS_MATCH,compare(started,did,s,f));
        params.put("start",Map.of("FCH","100","BCH","201"));
        assertEquals(Result.MISMATCH,compare(started,did,s,f));
        params.remove("start");
        assertEquals(Result.MISMATCH,compare(started,did,s,f));
        assertThrows(IllegalArgumentException.class,()->new Dealer(d.sid(),d.owner(),d.swapHallId(),d.revision(),20,5,fs,bitcoinCash));
        s.setActive(false);
        assertEquals(Result.INACTIVE,compare(d,did,s,f));
        s.setActive(true);
        params.put("swapHallId",digest("another"));
        assertEquals(Result.MISMATCH,compare(d,did,s,f));
        params.put("swapHallId",d.swapHallId());
        // Any published limit that differs from the watched side is a mismatch.
        for (var bad:List.of(Map.of("FCH",limits("2","1"),"BCH",limits("10","1")),
                Map.of("FCH",limits("30","2"),"BCH",limits("10","1")),
                Map.of("FCH",limits("30","1")))) {
            params.put("limits",bad);
            assertEquals(Result.MISMATCH,compare(d,did,s,f));
        }
        params.put("limits",Map.of("FCH",limits("30","1"),"BCH",limits("10","1")));
        assertEquals(Result.CURRENT_FIELDS_MATCH,compare(d,did,s,f));
        params.put("limits",Map.of("FCH",limits("30","01"),"BCH",limits("10","1")));
        assertEquals(Result.MISMATCH,compare(d,did,s,f));
        // A leftover fixed fee from the old terms is a mismatch too.
        params.put("limits",Map.of("FCH",Map.of("confirmations","30","feeRate","1","minOutput","546",
                "exposureBps","2000","refundFee","260"),"BCH",limits("10","1")));
        assertEquals(Result.MISMATCH,compare(d,did,s,f));
    }

    static Map<String,String> limits(String confirmations,String feeRate) {
        return Map.of("confirmations",confirmations,"feeRate",feeRate,"minOutput","546","exposureBps","2000");
    }
}
