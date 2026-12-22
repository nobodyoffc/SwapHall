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
                KeyTools.pubkeyToFchAddr(recovery),0,0,0,2,1000);
        Side bitcoinCash=new Side(KeyTools.pubkeyToBchBesh32Addr(dealer),KeyTools.pubkeyToBchBesh32Addr(vault),
                KeyTools.pubkeyToBchBesh32Addr(recovery),0,0,0,2,500);
        Dealer d = new Dealer(demo.sid(),demo.owner(),demo.swapHallId(),demo.revision(),20,5,side,bitcoinCash);
        String did = digest("draft");
        Service s = new Service();
        s.setOwner(d.owner()); s.setDealer(side.dealer()); s.setDealerPubkey(dealer);
        s.setId(d.sid()); s.setActive(true); s.setClosed(false);
        s.setType("SWAP_DEALER@No1_NrC7"); s.setServices(List.of(d.swapHallId()));
        Map<String,Object> params = new HashMap<>(Map.of("swapHallId",d.swapHallId(),"swapDealerDid",did,
                "vaultPubkey",vault,"recoveryPubkey",recovery,"refundFee",Map.of("FCH","1000","BCH","500")));
        s.setParams(params);
        Freer f = new Freer();
        f.setId(side.dealer()); f.setMaster(d.owner());
        assertEquals(Result.CURRENT_FIELDS_MATCH,compare(d,did,s,f));
        Side swapped=new Side(bitcoinCash.dealer(),bitcoinCash.recovery(),bitcoinCash.vault(),0,0,0,2,500);
        assertEquals(Result.MISMATCH,compare(new Dealer(d.sid(),d.owner(),d.swapHallId(),d.revision(),
                20,5,side,swapped),did,s,f));
        assertEquals(Result.MISSING,compare(d,did,s,null));
        assertEquals(Result.MISMATCH,compare(d,digest("other"),s,f));
        f.setMaster("another");
        assertEquals(Result.MISMATCH,compare(d,did,s,f));
        f.setMaster(d.owner());
        s.setActive(false);
        assertEquals(Result.INACTIVE,compare(d,did,s,f));
        s.setActive(true);
        params.put("swapHallId",digest("another"));
        assertEquals(Result.MISMATCH,compare(d,did,s,f));
        params.put("swapHallId",d.swapHallId());
        params.put("refundFee",Map.of("FCH","01000","BCH","500"));
        assertEquals(Result.MISMATCH,compare(d,did,s,f));
    }
}
