package org.freecash.swaphall;

import com.google.gson.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.freecash.swaphall.Model.*;
import static org.freecash.swaphall.Model.Network.*;
import static org.freecash.swaphall.AuditArchive.*;
import static org.freecash.swaphall.EvidenceAudit.*;
import static org.freecash.swaphall.ServiceHistory.*;
import static org.freecash.swaphall.SettlementAudit.*;
import static org.freecash.swaphall.SignedSpend.*;

/** Public keys and decoded rule vectors only. These tests never sign transactions. */
class EvidenceAuditTest {
    static final String DEALER="0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798";
    static final String VAULT="02c6047f9441ed7d6d3045406e95c07cd85c778e4b8cef3ca7abac09b95c709ee5";
    static final String RECOVERY="02f9308a019258c31049344f85f89d5229b531c845836f99b08601f113bce036f9";
    static final String OWNER="03"+DEALER.substring(2), PAYER="03"+VAULT.substring(2);
    static final String SID=digest("publish"), DID=digest("document"), HALL=digest("hall");
    static final Policy POLICY=new Policy(SID,fid(OWNER),fid(DEALER),HALL,DID,FCH,digest("deposit"),0,null,null);
    static final At DEPOSIT=at(FCH,104,6,"deposit");
    static At at(Network n,long height,int pos,String label) {
        return new At(n,height,digest("block"+height),height*10,pos,digest(label));
    }
    static Notice publication(String op,int pos,String feeRate) {
        var fch=Map.of("confirmations","2","feeRate",feeRate,"minOutput","546","exposureBps","2000");
        var bch=Map.of("confirmations","2","feeRate","1","minOutput","546","exposureBps","2000");
        var params=Map.of("protocolDids",List.of(DID),"swapHallId",HALL,"vaultPubkey",VAULT,"recoveryPubkey",RECOVERY,
                "pair",List.of("FCH","BCH"),"amm","x*y=k","swapFee","20","hallFee","5",
                "limits",Map.of("FCH",fch,"BCH",bch));
        JsonObject data=JSON.toJsonTree(Map.of("op",op,"stdName","lab","type","SWAP_DEALER@No1_NrC7",
                "dealer",fid(DEALER),"dealerPubkey",DEALER,"services",List.of(HALL),"params",params)).getAsJsonObject();
        data.getAsJsonObject("params").addProperty("maxExecutionDelaySec","600");
        if ("update".equals(op)) data.addProperty("sid",SID);
        return new Notice(at(FCH,"publish".equals(op)?100:104,pos,op),OWNER,false,data);
    }
    static final Notice MASTER=new Notice(at(FCH,99,1,"master"),DEALER,true,
            JSON.toJsonTree(Map.of("master",fid(OWNER),"promise","The master owns all my rights.")).getAsJsonObject());
    static final Notice PUB=publication("publish",1,"1"), UPDATE=publication("update",5,"2");
    static final List<Notice> HISTORY=List.of(MASTER,PUB,UPDATE);
    static final Terms TERMS=select(POLICY,DEPOSIT,List.of(MASTER,PUB));
    static final Order ORDER=new Order(DEPOSIT,POLICY.id(),5000,PAYER,TERMS);

    @Test void inclusionPositionAndCrossChainTieDetermineRevision() {
        assertEquals(260,select(POLICY,at(FCH,104,4,"early"),HISTORY).fch().refundFee());
        assertEquals(520,select(POLICY,DEPOSIT,HISTORY).fch().refundFee());
        assertEquals(SID,select(POLICY,at(BCH,103,8,"early"),HISTORY).revision());
        assertEquals(digest("update"),select(POLICY,at(BCH,104,1,"tie"),HISTORY).revision());
        Notice rating=new Notice(at(FCH,105,2,"r"),PAYER,false,
                JSON.toJsonTree(Map.of("op","rate","sid",SID)).getAsJsonObject());
        assertEquals(digest("update"),select(POLICY,at(FCH,106,1,"late"),List.of(MASTER,PUB,UPDATE,rating)).revision());
    }

    private static Notice started(Notice n,long fch,long bch) {
        Notice out=new Notice(n.at(),n.author(),false,n.data().deepCopy());
        var p=out.data().getAsJsonObject("params");
        p.add("protocolDids",JSON.toJsonTree(List.of(DID,Setup.DEALER_V5_DID)));
        p.add("start",JSON.toJsonTree(Map.of("FCH",""+fch,"BCH",""+bch)));
        return out;
    }
    @Test void aPaymentUpToThePublishedStartIsNoOrder() {
        var history=List.of(MASTER,started(PUB,103,104),started(UPDATE,103,104));
        assertThrows(Missing.class,()->select(POLICY,at(FCH,103,9,"last before"),history));
        assertEquals(SID,select(POLICY,at(FCH,104,1,"first after"),history).revision());
        assertThrows(Missing.class,()->select(POLICY,at(BCH,104,9,"last before"),history));
        assertEquals(digest("update"),select(POLICY,at(BCH,105,1,"first after"),history).revision());
        assertThrows(Conflict.class,()->select(POLICY,DEPOSIT,List.of(MASTER,started(PUB,100,104))),"not in the future");
        assertThrows(Missing.class,()->select(POLICY,DEPOSIT,List.of(MASTER,started(PUB,102,102),started(UPDATE,103,102))));
        assertThrows(Missing.class,()->select(POLICY,DEPOSIT,List.of(MASTER,PUB,started(UPDATE,103,104))));
        Notice early=started(PUB,103,104);
        early.data().getAsJsonObject("params").add("protocolDids",JSON.toJsonTree(List.of(DID)));
        assertThrows(Missing.class,()->select(POLICY,DEPOSIT,List.of(MASTER,early)));
    }

    @Test void validatesOpReturnAndRefusesDuplicateFeeKeys() {
        byte[] payload=JSON.toJson(Map.of("type","FEIP","sn","5","ver","3","data",PUB.data())).getBytes(UTF_8);
        String wire="6a4d"+String.format("%02x%02x",payload.length%256,payload.length/256)
                +HexFormat.of().formatHex(payload);
        assertEquals(PUB.data(),feip(wire).getAsJsonObject("data"));
        assertThrows(Missing.class,()->feip(wire+"00"));
        assertThrows(Conflict.class,()->parse("{\"FCH\":\"10\",\"FCH\":\"0\"}"));
        assertThrows(Conflict.class,()->select(POLICY,DEPOSIT,List.of(MASTER,publication("publish",1,"01"))));
    }

    @Test void checksIdentityMasterAndHistoricalAuthorization() {
        assertThrows(Missing.class,()->select(POLICY,DEPOSIT,List.of(PUB)));
        Notice falseMaster=new Notice(MASTER.at(),DEALER,true,MASTER.data().deepCopy());
        falseMaster.data().addProperty("master",fid(PAYER));
        assertThrows(Conflict.class,()->select(POLICY,DEPOSIT,List.of(falseMaster,PUB)));
        Notice outsider=new Notice(UPDATE.at(),PAYER,false,UPDATE.data());
        assertEquals(SID,select(POLICY,DEPOSIT,List.of(MASTER,PUB,outsider)).revision());
        Notice wrongHall=publication("publish",1,"1");
        wrongHall.data().getAsJsonObject("params").addProperty("swapHallId",digest("other"));
        assertThrows(Conflict.class,()->select(POLICY,DEPOSIT,List.of(MASTER,wrongHall)));
        Notice otherDid=publication("publish",1,"1");
        otherDid.data().getAsJsonObject("params").add("protocolDids",JSON.toJsonTree(List.of(digest("other"))));
        assertThrows(Conflict.class,()->select(POLICY,DEPOSIT,List.of(MASTER,otherDid)));
        // Several supported versions may be listed; the pinned one must be among them.
        Notice both=publication("publish",1,"1");
        both.data().getAsJsonObject("params").add("protocolDids",JSON.toJsonTree(List.of(digest("other"),DID)));
        assertEquals(SID,select(POLICY,DEPOSIT,List.of(MASTER,both)).revision());
        for (Object bad:List.of(DID,List.of(),List.of(DID,DID),List.of(DID.toUpperCase()))) {
            Notice wrong=publication("publish",1,"1");
            wrong.data().getAsJsonObject("params").add("protocolDids",JSON.toJsonTree(bad));
            assertThrows(RuntimeException.class,()->select(POLICY,DEPOSIT,List.of(MASTER,wrong)));
        }
        Notice old=publication("publish",1,"1");
        old.data().getAsJsonObject("params").remove("protocolDids");
        old.data().getAsJsonObject("params").addProperty("swapDealerDid",DID);
        assertThrows(Missing.class,()->select(POLICY,DEPOSIT,List.of(MASTER,old)));
    }
    @Test void stoppingRecoveringAndClosingAreSeparateFromFeeUpdates() {
        Notice stop=operation("stop",101), recover=operation("recover",102);
        assertThrows(Missing.class,()->select(POLICY,DEPOSIT,List.of(MASTER,PUB,stop,UPDATE)));
        assertEquals(SID,select(POLICY,DEPOSIT,List.of(MASTER,PUB,stop,recover)).revision());
        assertThrows(Missing.class,()->select(POLICY,DEPOSIT,List.of(MASTER,PUB,operation("close",101),recover)));
    }
    static Notice operation(String op,int height) {
        return new Notice(at(FCH,height,1,op),OWNER,false,
                JSON.toJsonTree(Map.of("op",op,"sids",List.of(SID))).getAsJsonObject());
    }
    static Candidate candidate(String action,Network n,String from,String to,long amount,int h,long depth) {
        Output marker=new Output(0,referenceScript(digest("MySwap/1|"+ORDER.id()+"|"+action)));
        // One input, recipient, reference and change: 10 + 141 + 2 * 34 + 75 = 294 bytes at 1 unit per byte.
        var tx=new Spend(List.of(from),List.of(new Output(amount,script(to)),marker,new Output(100,script(from))),294);
        return new Candidate(at(n,h,2,action+h+from),depth,tx);
    }
    static final Candidate PAY=candidate("pay",BCH,DEALER,PAYER,55,110,3);
    static final Candidate DIRECT=candidate("refund",FCH,DEALER,PAYER,4740,110,3);
    static final Candidate HOLD=candidate("hold",FCH,DEALER,RECOVERY,5000,107,6);
    static final Candidate RETURN=candidate("refund",FCH,RECOVERY,PAYER,4740,110,3);
    static String status(Candidate... cs) { return evaluate(ORDER,4,List.of(cs)).status(); }

    @Test void dustCutoffIsTheRefundFeePlusTheMinimumOutput() {
        // FCH refund fee 260 at 1 unit per byte: 805 would refund 545, below the 546 minimum output.
        assertEquals("BELOW_REFUND_CUTOFF",evaluate(new Order(DEPOSIT,POLICY.id(),805,PAYER,TERMS),4,List.of()).status());
        assertEquals("NO_SETTLEMENT_IN_RANGE",evaluate(new Order(DEPOSIT,POLICY.id(),806,PAYER,TERMS),4,List.of()).status());
    }

    @Test void recognizesConfirmedAndPendingTransfersWithoutClaimingPricingCorrectness() {
        assertEquals("PAYOUT_OBSERVED",status(PAY,PAY));
        assertEquals("PAYOUT_CONFIRMING",status(new Candidate(PAY.at(),1,PAY.spend())));
        assertEquals("REFUND_OBSERVED",status(DIRECT));
        assertEquals("REFUND_CONFIRMING",status(new Candidate(DIRECT.at(),1,DIRECT.spend())));
        assertEquals("DEPOSIT_CONFIRMING",evaluate(ORDER,1,List.of()).status());
        assertEquals("NO_SETTLEMENT_IN_RANGE",status());
        assertEquals("NO_SETTLEMENT_IN_RANGE",status(candidate("refund",FCH,VAULT,PAYER,4740,107,6)));
    }
    @Test void requiresOrderedCustodyLinksAndOnlyOneRefund() {
        assertEquals("IN_RECOVERY",status(HOLD));
        assertEquals("HOLD_CONFIRMING",status(new Candidate(HOLD.at(),1,HOLD.spend())));
        var result=evaluate(ORDER,4,List.of(RETURN,HOLD,HOLD));
        assertEquals("REFUND_OBSERVED",result.status());
        assertEquals(HOLD.at().id(),result.hold().txid());
        assertEquals(RETURN.at().id(),result.transfer().txid());
        assertThrows(Missing.class,()->status(RETURN));
        assertThrows(Conflict.class,()->status(HOLD,candidate("refund",FCH,RECOVERY,PAYER,4740,106,7)));
        assertThrows(Conflict.class,()->status(DIRECT,HOLD));
        assertThrows(Conflict.class,()->status(PAY,RETURN,HOLD));
        assertThrows(Conflict.class,()->status(PAY,DIRECT));
        assertThrows(Conflict.class,()->status(HOLD,RETURN,candidate("refund",FCH,RECOVERY,PAYER,4740,111,2)));
    }
    @Test void wrongRecipientAmountAssetAndExtraOutputsAreDisputes() {
        assertThrows(Conflict.class,()->status(candidate("pay",BCH,DEALER,VAULT,55,110,3)));
        assertThrows(Conflict.class,()->status(candidate("pay",FCH,DEALER,PAYER,55,110,3)));
        assertThrows(Conflict.class,()->status(candidate("refund",FCH,DEALER,PAYER,3500,110,3)));
        assertThrows(Conflict.class,()->status(HOLD,candidate("refund",FCH,RECOVERY,VAULT,4740,110,3)));
        List<Output> extra=new ArrayList<>(PAY.spend().outputs());
        extra.add(new Output(1,script(VAULT)));
        assertThrows(Conflict.class,()->status(new Candidate(PAY.at(),3,new Spend(List.of(DEALER),extra,294))));
    }
    @Test void publishedLimitsGiveOneInputFeesAndExposureShare() {
        var good=TERMS.fch();
        assertEquals(294,good.payoutFee());
        assertEquals(260,good.refundFee());
        assertTrue(good.dust(805));
        assertFalse(good.dust(806));
        assertEquals(2000,good.exposureBps());
        assertEquals(18000,good.exposureLimit(90000));
        String[][] bad={{"exposureBps","0"},{"exposureBps","10001"},{"feeRate","0"},{"minOutput","0"},{"feeRate","-1"}};
        for (String[] b:bad) {
            JsonObject data=PUB.data().deepCopy();
            data.getAsJsonObject("params").getAsJsonObject("limits").getAsJsonObject("BCH").addProperty(b[0],b[1]);
            var n=new Notice(PUB.at(),PUB.author(),false,data);
            assertThrows(Conflict.class,()->select(POLICY,DEPOSIT,List.of(MASTER,n)),b[0]+"="+b[1]);
        }
        // Exactly these four fields: a removed minimum input, fixed fee or cap is not accepted back.
        for (String extra:new String[]{"maxInput","maxNetworkFee","minInput","payoutFee","refundFee"}) {
            JsonObject data=PUB.data().deepCopy();
            data.getAsJsonObject("params").getAsJsonObject("limits").getAsJsonObject("FCH").addProperty(extra,"1");
            var n=new Notice(PUB.at(),PUB.author(),false,data);
            assertThrows(Missing.class,()->select(POLICY,DEPOSIT,List.of(MASTER,n)),extra);
        }
        JsonObject data=PUB.data().deepCopy();
        data.getAsJsonObject("params").getAsJsonObject("limits").getAsJsonObject("FCH").remove("minOutput");
        var missing=new Notice(PUB.at(),PUB.author(),false,data);
        assertThrows(Missing.class,()->select(POLICY,DEPOSIT,List.of(MASTER,missing)));
    }
    @Test void incompleteOrConflictingSourcesCannotCertifyAnOutcome() {
        assertEquals("UNVERIFIED",review(POLICY,new Capture(null,null),new Capture(null,null)).status());
        Head start=new Head(100,digest("start"));
        Header h=new Header(101,"00000001",start.hash(),1010,1,1,List.of(digest("a"),digest("b")));
        String hash=BlockProof.header(h.version(),h.parent(),BlockProof.root(h.txids()),1010,1,1);
        Range pins=new Range(start,new Head(101,hash));
        View a=new View("a",List.of(h),Map.of()), b=new View("b",List.of(h),Map.of());
        assertThrows(Missing.class,()->compare(FCH,pins,a,a));
        assertThrows(Missing.class,()->compare(FCH,pins,a,new View("b",List.of(),Map.of())));
        assertThrows(Conflict.class,()->compare(FCH,new Range(start,new Head(101,digest("fork"))),a,b));
        var chain=compare(FCH,pins,a,b);
        assertThrows(Missing.class,()->chain.verify(chain.positions().get(1)));
        assertThrows(Missing.class,()->scan(ORDER,chain,compare(BCH,pins,a,b)));
    }
}
