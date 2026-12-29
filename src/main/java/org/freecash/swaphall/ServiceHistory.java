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
    /**
     * Published per asset: feeRate in base units per byte and the chain's minimum output. The
     * customer pays the fee of a one-input transaction to them, reference included; the dealer
     * pays for any further inputs. Outstanding deliveries are capped at exposureBps of the
     * confirmed reserve.
     */
    record Side(int confirmations,long feeRate,long minOutput,int exposureBps) {
        /** Charged on a refund: one input, the customer's output and the reference (260 bytes). */
        long refundFee() { return Model.Side.fee(Network.FCH,feeRate,1,1); }
        /** Charged on a payout: one input, the customer's output, change and the reference (294 bytes). */
        long payoutFee() { return Model.Side.fee(Network.FCH,feeRate,1,2); }
        /** A payment whose refund would fall below the minimum output is dust the dealer keeps, unless it is swapped (FBSP1V3). */
        boolean dust(long amount) { return amount-refundFee()<minOutput; }
        /** floor(confirmed reserve * exposureBps / 10000). */
        long exposureLimit(long reserve) {
            check(reserve>=0,"Negative reserve");
            return java.math.BigInteger.valueOf(reserve).multiply(java.math.BigInteger.valueOf(exposureBps))
                    .divide(java.math.BigInteger.valueOf(10_000)).longValueExact();
        }
    }
    record Terms(String revision,String dealer,String vault,String recovery,int swapBps,int hallBps,
                 long maxExecutionDelaySec,Side fch,Side bch,Long fchStart,Long bchStart) {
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
                    check(terms.fchStart==null || terms.fchStart>at.height(),"Start height not in the future");
                    active=true;
                }
                case "update" -> {
                    need(terms!=null,"Missing publication");
                    check(policy.sid().equals(text(data,"sid")),"Wrong update SID");
                    Terms next=terms(policy,at,data);
                    need(next.dealer.equals(terms.dealer) && next.vault.equals(terms.vault)
                            && next.recovery.equals(terms.recovery),"Key migration requires historical review");
                    // Whether it was postponed in time needs the other chain's blocks: Setup.checkStart.
                    need(Objects.equals(next.fchStart,terms.fchStart) && Objects.equals(next.bchStart,terms.bchStart),
                            "Changed start height requires review");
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
        Long start=deposit.network()==Network.FCH ? terms.fchStart : terms.bchStart;
        need(start==null || deposit.height()>start,"Paid before the dealer's published start: not a swap");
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
        check(protocolDids(p).contains(policy.swapDealerDid())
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
        JsonObject limits=p.getAsJsonObject("limits");
        need(limits!=null && limits.keySet().equals(Set.of("FCH","BCH")),"Incomplete asset terms");
        return new Terms(at.id(),dealer,vault,recovery,swap,hall,delay,side(limits,"FCH"),side(limits,"BCH"),
                start(p,"FCH"),start(p,"BCH"));
    }
    static Long start(JsonObject p,String code) {
        if (!p.has("start")) return null;
        need(p.get("start").isJsonObject() && p.getAsJsonObject("start").keySet().equals(Set.of("FCH","BCH"))
                && protocolDids(p).contains(Setup.DEALER_V5_DID),"Unsupported published start");
        return units(p.getAsJsonObject("start"),code);
    }
    /** The published {@code protocolDids}: a non-empty array of distinct 64-hex document DIDs. */
    static List<String> protocolDids(JsonObject p) {
        need(p.has("protocolDids") && p.get("protocolDids").isJsonArray(),"Missing or unsupported field protocolDids");
        List<String> dids=new ArrayList<>();
        for (var e:p.getAsJsonArray("protocolDids")) {
            need(e.isJsonPrimitive() && e.getAsJsonPrimitive().isString(),"Unsupported protocol DID");
            String did=e.getAsString();
            check(did.matches("[0-9a-f]{64}") && !dids.contains(did),"Invalid or repeated protocol DID");
            dids.add(did);
        }
        need(!dids.isEmpty(),"No protocol DID");
        return List.copyOf(dids);
    }
    static final Set<String> LIMIT_FIELDS=Set.of("confirmations","feeRate","minOutput","exposureBps");
    static Side side(JsonObject limits,String code) {
        JsonObject l=limits.getAsJsonObject(code);
        need(l!=null && l.keySet().equals(LIMIT_FIELDS),"Missing or extra asset limits");
        long bps=units(l,"exposureBps");
        check(bps>0 && bps<=10_000,"Invalid exposure share");
        Side s=new Side(Math.toIntExact(units(l,"confirmations")),units(l,"feeRate"),units(l,"minOutput"),(int)bps);
        check(s.confirmations>0 && s.feeRate>0 && s.minOutput>0,"Invalid asset limits");
        // Both charges must stay within a long.
        s.payoutFee();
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
