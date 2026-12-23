package org.freecash.swaphall;

import com.google.gson.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.freecash.swaphall.Model.*;
import static org.freecash.swaphall.EvidenceAudit.*;
import static org.freecash.swaphall.AuditArchive.*;
import static org.freecash.swaphall.SignedSpend.*;

/** A deliberately narrow, pinned FCH/BCH service profile for the observation lab. */
final class ServiceHistory {
    record Side(int confirmations,long refundFee,long minInput,long maxInput,long maxNetworkFee,
                long feeRate,int exposureBps,long exposureCap) {
        /** A payment whose refund would fall below the relay minimum is dust the dealer keeps. */
        boolean dust(long amount) { return amount-refundFee<RELAY_MINIMUM; }
        /** The published rate times the payout's size, fixed when the dealer commits it. */
        long payoutFee(int inputs,int p2pkhOutputs) {
            check(inputs>0 && inputs<252 && p2pkhOutputs>0 && p2pkhOutputs<252,"Unsupported payout shape");
            return Math.multiplyExact(feeRate,10+141L*inputs+34L*p2pkhOutputs+REFERENCE_OUTPUT);
        }
        /** min(floor(confirmed reserve * exposureBps / 10000), exposureCap). */
        long exposureLimit(long reserve) {
            check(reserve>=0,"Negative reserve");
            return Math.min(java.math.BigInteger.valueOf(reserve).multiply(java.math.BigInteger.valueOf(exposureBps))
                    .divide(java.math.BigInteger.valueOf(10_000)).longValueExact(),exposureCap);
        }
    }
    /** Smallest relayable P2PKH output on FCH and BCH, in base units. */
    static final long RELAY_MINIMUM=546;
    /** The zero-value 6a20 settlement reference output, in bytes. */
    static final int REFERENCE_OUTPUT=43;
    /** At most this many inputs fund one payout; the published fee cap must cover such a payout. */
    static final int MAX_PAYOUT_INPUTS=20;
    record Terms(String revision,String dealer,String vault,String recovery,int swapBps,int hallBps,
                 long maxExecutionDelaySec,Side fch,Side bch) {
        Side side(Network n) { return n==Network.FCH ? fch : bch; }
    }
    record Notice(At at,String author,boolean master,JsonObject data) {}

    static boolean applies(At at,At deposit) {
        return deposit.network()==Network.FCH ? at.before(deposit) : at.time()<=deposit.time();
    }
    static Terms resolve(Policy policy,Chain fch,At deposit) {
        List<Notice> notices=new ArrayList<>();
        for (At at:fch.positions()) {
            if (!applies(at,deposit)) continue;
            List<Output> outputs=fch.outputs(at);
            for (Output output:outputs) {
                JsonObject envelope=feip(output.script());
                if (envelope==null) continue;
                boolean master="6".equals(text(envelope,"sn"));
                JsonObject data=envelope.getAsJsonObject("data");
                need(data!=null,"Missing FEIP data");
                if (!master && !targets(data,at,policy.sid())) continue;
                need(output.amount()==0 && outputs.stream().filter(o->o.script().startsWith("6a")).count()==1,
                        "Ambiguous registration metadata");
                Spend spend=fch.verify(at);
                need(spend.only(spend.first()),"Mixed registration signers");
                notices.add(new Notice(at,spend.first(),master,data));
            }
        }
        return select(policy,deposit,notices);
    }

    private static boolean targets(JsonObject data,At at,String sid) {
        if (sid.equals(at.id()) || new JsonPrimitive(sid).equals(data.get("sid"))) return true;
        return data.has("sids") && data.getAsJsonArray("sids").contains(new JsonPrimitive(sid));
    }

    static Terms select(Policy policy,At deposit,List<Notice> history) {
        Terms terms=null;
        boolean active=false, closed=false;
        Map<String,String> masters=new HashMap<>();
        At last=null;
        for (Notice n:history) {
            At at=n.at;
            check(at.network()==Network.FCH && (last==null || last.before(at)),"Unordered service history");
            last=at;
            if (!applies(at,deposit)) continue;
            JsonObject data=n.data;
            if (n.master) {
                if (new JsonPrimitive("The master owns all my rights.").equals(data.get("promise")))
                    masters.putIfAbsent(n.author,text(data,"master"));
                continue;
            }
            if (!targets(data,at,policy.sid())) continue;
            String op=text(data,"op");
            if ("rate".equals(op)) continue;
            if (!fid(n.author).equals(policy.owner())) {
                need(!Set.of("stop","recover","close").contains(op),"Delegated service operation needs review");
                if (at.id().equals(policy.sid())) throw new Conflict("Unexpected service owner");
                continue;
            }
            if (closed) continue;
            switch (op) {
                case "publish" -> {
                    check(terms==null && at.id().equals(policy.sid()) && !data.has("sid"),"Invalid publication");
                    terms=terms(policy,at,data);
                    active=true;
                }
                case "update" -> {
                    need(terms!=null,"Missing publication");
                    check(policy.sid().equals(text(data,"sid")),"Wrong update SID");
                    Terms next=terms(policy,at,data);
                    need(next.dealer.equals(terms.dealer) && next.vault.equals(terms.vault)
                            && next.recovery.equals(terms.recovery),"Key migration requires historical review");
                    terms=next;
                }
                case "stop","recover","close" -> {
                    need(terms!=null && data.getAsJsonArray("sids").contains(new JsonPrimitive(policy.sid())),
                            "Incomplete service operation");
                    active="recover".equals(op);
                    closed="close".equals(op);
                }
                default -> throw new Missing("Unsupported service operation");
            }
        }
        need(terms!=null,"No supported service publication at inclusion");
        need(active && !closed,"Service inactive at inclusion");
        need(masters.containsKey(terms.dealer),"Missing dealer master declaration");
        check(policy.owner().equals(masters.get(terms.dealer)),"Dealer master mismatch");
        return terms;
    }

    static JsonObject feip(String script) {
        if (!script.startsWith("6a")) return null;
        byte[] bytes=HexFormat.of().parseHex(script);
        if (bytes.length<2 || bytes.length==34 && bytes[1]==32) return null;
        int start=2, size=bytes[1]&255;
        if (size==76 && bytes.length>=3) { size=bytes[2]&255; start=3; }
        else if (size==77 && bytes.length>=4) { size=(bytes[2]&255)+256*(bytes[3]&255); start=4; }
        else if (size>75) throw new Missing("Unsupported FCH metadata encoding");
        need(bytes.length==start+size,"Ambiguous FCH metadata pushes");
        String value=new String(bytes,start,size,StandardCharsets.UTF_8);
        if (!value.trim().startsWith("{")) return null;
        need(!value.contains("\ufffd"),"Invalid FEIP text");
        JsonObject json=AuditArchive.parse(value);
        if (!new JsonPrimitive("FEIP").equals(json.get("type"))) return null;
        String sn=text(json,"sn");
        if (!sn.equals("5") && !sn.equals("6")) return null;
        need(text(json,"ver").equals(sn.equals("5")?"3":"1"),"Unsupported registration version");
        return json;
    }

    private static Terms terms(Policy policy,At at,JsonObject data) {
        need(!text(data,"stdName").isBlank() && "SWAP_DEALER@No1_NrC7".equals(text(data,"type")),
                "Unsupported service");
        JsonObject p=data.getAsJsonObject("params");
        need(p!=null && hex(policy.swapDealerDid()) && hex(policy.swapHallId()),"Missing local protocol pins");
        check(policy.swapDealerDid().equals(text(p,"swapDealerDid"))
                && policy.swapHallId().equals(text(p,"swapHallId"))
                && data.getAsJsonArray("services").contains(new JsonPrimitive(policy.swapHallId())),
                "Protocol DID or hall mismatch");
        String dealer=text(data,"dealerPubkey"),vault=text(p,"vaultPubkey"),recovery=text(p,"recoveryPubkey");
        check(fid(dealer).equals(text(data,"dealer")) && new HashSet<>(List.of(
                policy.owner(),fid(dealer),fid(vault),fid(recovery))).size()==4,"Service key mismatch or reuse");
        need("x*y=k".equals(text(p,"amm")) && JSON.toJson(List.of("FCH","BCH")).equals(p.get("pair").toString()),
                "Unsupported pair or curve");
        int swap=Math.toIntExact(units(p,"swapFee")),hall=Math.toIntExact(units(p,"hallFee"));
        long delay=units(p,"maxExecutionDelaySec");
        check((long)swap+hall<10000 && delay>0,"Invalid published fees or execution delay");
        JsonObject fees=p.getAsJsonObject("refundFee"),limits=p.getAsJsonObject("limits");
        need(fees!=null && limits!=null && fees.keySet().equals(Set.of("FCH","BCH"))
                && limits.keySet().equals(fees.keySet()),"Incomplete fee schedule");
        return new Terms(at.id(),dealer,vault,recovery,swap,hall,delay,
                side(fees,limits,"FCH"),side(fees,limits,"BCH"));
    }
    static final Set<String> LIMIT_FIELDS=Set.of("confirmations","minInput","maxInput","maxNetworkFee",
            "feeRate","exposureBps","exposureCap");
    static Side side(JsonObject fees,JsonObject limits,String code) {
        JsonObject l=limits.getAsJsonObject(code);
        need(l!=null && l.keySet().equals(LIMIT_FIELDS),"Missing or extra asset limits");
        long bps=units(l,"exposureBps");
        check(bps>0 && bps<=10_000,"Invalid exposure share");
        Side s=new Side(Math.toIntExact(units(l,"confirmations")),units(fees,code),units(l,"minInput"),
                units(l,"maxInput"),units(l,"maxNetworkFee"),units(l,"feeRate"),(int)bps,units(l,"exposureCap"));
        // Every swappable payment must stay refundable if its execution fails, and the fee cap
        // must cover the largest payout the dealer may build.
        check(s.confirmations>0 && s.refundFee>=0 && !s.dust(s.minInput) && s.maxInput>=s.minInput
                && s.feeRate>0 && s.exposureCap>0
                && s.maxNetworkFee>=s.payoutFee(MAX_PAYOUT_INPUTS,2),"Invalid asset limits");
        return s;
    }
    private static String text(JsonObject o,String field) {
        need(o!=null && o.has(field) && o.get(field).isJsonPrimitive()
                && o.getAsJsonPrimitive(field).isString(),"Missing or unsupported field "+field);
        return o.get(field).getAsString();
    }
    private static long units(JsonObject o,String field) {
        String value=text(o,field);
        check(value.matches("0|[1-9][0-9]{0,18}"),"Invalid base units or rate");
        return Long.parseLong(value);
    }
}
