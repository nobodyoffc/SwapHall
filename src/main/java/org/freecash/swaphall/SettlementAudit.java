package org.freecash.swaphall;

import java.util.*;

import static org.freecash.swaphall.Model.*;
import static org.freecash.swaphall.AuditArchive.*;
import static org.freecash.swaphall.EvidenceAudit.*;
import static org.freecash.swaphall.ServiceHistory.*;
import static org.freecash.swaphall.SignedSpend.*;

/** Inspect both networks, including possible competing outcomes, before returning a transfer result. */
final class SettlementAudit {
    record Transfer(String action, Network network,String txid,long amount,long fee,long depth) {}
    record Result(String status,Transfer hold,Transfer transfer) {}
    record Candidate(At at,long depth,Spend spend) {}
    record Order(At at,String id,long amount,String payer,Terms terms) {
        Map<String,String> references() {
            Map<String,String> map=new HashMap<>();
            for (String action:List.of("pay","hold","refund"))
                map.put("6a20"+digest("MySwap/1|"+id+"|"+action),action);
            return map;
        }
    }

    static Result scan(Order order,Chain input,Chain other) {
        List<Candidate> candidates=new ArrayList<>();
        var refs=order.references();
        for (Chain chain:List.of(input,other)) {
            for (At at:chain.positions()) {
                if (chain==input && !order.at.before(at)) continue;
                // Any missing raw transaction can conceal a competing marker.
                if (chain.outputs(at).stream().anyMatch(o->refs.containsKey(o.script())))
                    candidates.add(new Candidate(at,chain.depth(at),chain.verify(at)));
            }
        }
        return evaluate(order,input.depth(order.at),candidates);
    }

    static Result evaluate(Order order,long inputDepth,List<Candidate> candidates) {
        Terms terms=order.terms;
        Network net=order.at.network();
        ServiceHistory.Side side=terms.side(net);
        Map<String,String> refs=order.references();
        Transfer hold=null, result=null;
        At heldAt=null, refundedAt=null;
        boolean viaRecovery=false;
        Map<String,Candidate> seen=new HashMap<>();
        for (Candidate c:candidates) {
            At at=c.at;
            Spend tx=c.spend;
            Candidate prior=seen.putIfAbsent(at.network()+":"+at.id(),c);
            if (prior!=null) {
                check(prior.equals(c),"Inconsistent duplicate transaction");
                continue;
            }
            List<Output> markers=tx.outputs().stream().filter(o->refs.containsKey(o.script())).toList();
            if (markers.isEmpty()) continue;
            boolean dealer=tx.only(terms.dealer()), recovery=tx.only(terms.recovery());
            if (!dealer && !recovery) {
                need(!tx.keys().contains(terms.dealer()) && !tx.keys().contains(terms.recovery()),
                        "Mixed settlement authority");
                continue; // Unrelated sender copied a public reference.
            }
            check(markers.size()==1 && markers.get(0).amount()==0,"Multiple or nonzero references");
            String action=refs.get(markers.get(0).script());
            boolean payout="pay".equals(action), custody="hold".equals(action);
            check(!recovery || "refund".equals(action),"Wrong authority for action");
            check(payout==(at.network()!=net),"Wrong settlement network");
            if (!payout) check(order.at.before(at),"Return precedes deposit");
            String to=script(custody ? terms.recovery() : order.payer);
            String change=script(tx.first());
            check(!to.equals(change),"Ambiguous self payment");
            long received=0;
            for (Output out:tx.outputs()) {
                if (out.equals(markers.get(0))) continue;
                check(out.amount()>0,"Unexpected zero output");
                if (out.script().equals(change)) continue;
                check(out.script().equals(to) && received==0,"Wrong or ambiguous settlement recipient");
                received=out.amount();
            }
            check(received>0,"Missing customer or custody output");
            if (payout) {
                need(at.time()>=order.at.time(),"Payout clock precedes deposit. Reconcile chain clocks");
                check(order.amount>=side.minInput() && order.amount<=side.maxInput(),"Payment outside swap limits");
                ServiceHistory.Side out=terms.side(at.network());
                check(tx.fee()<=out.maxNetworkFee(),"Network fee exceeds cap");
                // Fixed at commitment: the published rate times the payout's size.
                check(tx.fee()==out.payoutFee(tx.keys().size(),tx.outputs().size()-1),
                        "Network fee differs from the published rate");
            } else if (custody) {
                check(!side.dust(order.amount) && received==order.amount,"Unexpected Recovery amount");
            } else {
                check(received==order.amount-side.refundFee(),"Refund does not match original fixed fee");
            }
            Transfer link=new Transfer(action,at.network(),at.id(),received,tx.fee(),c.depth);
            if (custody) {
                check(hold==null,"Multiple custody transfers");
                heldAt=at;
                hold=link;
            } else {
                check(result==null,"Competing settlements");
                result=link;
                viaRecovery=recovery;
                if (recovery) refundedAt=at;
            }
        }
        if (viaRecovery) {
            need(hold!=null,"Recovery refund lacks its original hold");
            check(heldAt.before(refundedAt),"Recovery refund precedes custody");
            need(hold.depth>=side.confirmations(),"Unconfirmed custody link");
        } else check(hold==null || result==null,"Direct settlement competes with custody transfer");
        if (inputDepth<side.confirmations()) {
            need(hold==null && result==null,"Transfer before deposit depth needs review");
            return new Result("DEPOSIT_CONFIRMING",null,null);
        }
        if (result!=null) {
            boolean confirmed=result.depth>=terms.side(result.network).confirmations();
            String status="pay".equals(result.action) ? (confirmed?"PAYOUT_OBSERVED":"PAYOUT_CONFIRMING")
                    : (confirmed?"REFUND_OBSERVED":"REFUND_CONFIRMING");
            return new Result(status,hold,result);
        }
        if (hold!=null) return new Result(hold.depth>=side.confirmations()?
                "IN_RECOVERY":"HOLD_CONFIRMING",hold,null);
        return new Result(side.dust(order.amount)?"BELOW_REFUND_CUTOFF":"NO_SETTLEMENT_IN_RANGE",null,null);
    }
}
