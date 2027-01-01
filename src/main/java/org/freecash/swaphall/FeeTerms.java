package org.freecash.swaphall;

import com.google.gson.*;
import core.crypto.KeyTools;
import data.feipData.ServiceHistory;
import java.util.*;

import static org.freecash.swaphall.Model.*;

/**
 * Where hall fees and swap fees go and from how much on, as the published services say (FBSP1V6, "Fee
 * payments"). A change of an address or a minimum counts only {@link #WAIT} FCH blocks after its block,
 * and a payment to an address that applied at any time in the {@link #WAIT} blocks before it is valid.
 * Everything here is a pure reading of histories both FCH sources agreed on.
 */
final class FeeTerms {
    private FeeTerms() {}
    static final int WAIT=1440;

    /** The owner's publication and updates, oldest first: the revisions FEIP5 counts. */
    static List<ServiceHistory> owned(List<ServiceHistory> history) {
        List<ServiceHistory> out=new ArrayList<>();
        String owner=null;
        for (var h:history) {
            if ("publish".equals(h.getOp())) {
                require(owner==null,"A service published twice");
                owner=h.getSigner();
            } else if (!"update".equals(h.getOp())) continue;
            if (owner==null || !owner.equals(h.getSigner())) continue;
            require(h.getHeight()!=null && h.getIndex()!=null && h.getTime()!=null,"A service revision without its block");
            out.add(h);
        }
        require(!out.isEmpty(),"No publication of a service");
        return List.copyOf(out);
    }
    static JsonObject params(ServiceHistory r) {
        var p=r.getParams()==null?null:JSON.toJsonTree(r.getParams());
        return p!=null && p.isJsonObject()?p.getAsJsonObject():new JsonObject();
    }
    static String text(JsonObject o,String field) {
        var e=o.get(field);
        return e!=null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString()?e.getAsString():null;
    }
    private static long units(JsonObject o,String field) {
        String v=text(o,field);
        require(v!=null && v.matches("0|[1-9][0-9]{0,17}"),"Invalid published field "+field);
        return Long.parseLong(v);
    }
    static boolean lists(ServiceHistory r,String did) {
        var d=params(r).get("protocolDids");
        return d!=null && d.isJsonArray() && d.getAsJsonArray().contains(new JsonPrimitive(did));
    }
    /** The hall a dealer's revision names, or null. */
    static String hall(ServiceHistory r) {
        String sid=text(params(r),"swapHallId");
        return hex(sid)?sid:null;
    }

    /** The dealer's revision in force at a payment's inclusion: FCH by position, the other chains by time. Null before the first. */
    static ServiceHistory at(List<ServiceHistory> dealer,Event e) {
        ServiceHistory in=null;
        for (var r:dealer) if (e.network()==Network.FCH
                ? r.getHeight()<e.block().height() || r.getHeight()==e.block().height() && r.getIndex()<e.position()
                : r.getTime()<=e.included()) in=r;
        return in;
    }
    static long rate(ServiceHistory r,String field) {
        long bps=units(params(r),field);
        require(bps<10_000,"Invalid published fee");
        return bps;
    }
    /** One side's published terms that fees depend on. */
    record Limits(int confirmations,long feeRate,long minOutput) {
        /** 100 times the fee of a payout with one input: the network takes at most 1% of a payment. */
        long floor(Network n) { return Math.multiplyExact(100L,Side.fee(n,feeRate,1,2)); }
    }
    static Limits limits(ServiceHistory r,Network n) {
        var all=params(r).get("limits");
        var l=all!=null && all.isJsonObject()?all.getAsJsonObject().get(n.name()):null;
        require(l!=null && l.isJsonObject(),"Missing published limits");
        var o=l.getAsJsonObject();
        long depth=units(o,"confirmations"),fee=units(o,"feeRate"),min=units(o,"minOutput");
        require(depth>0 && depth<100_000 && fee>0 && min>0,"Invalid published limits");
        return new Limits((int)depth,fee,min);
    }

    /** The revision that counts at FCH height {@code h}: the last one whose block is {@link #WAIT} below it, or null. */
    static ServiceHistory counting(List<ServiceHistory> all,long h) {
        ServiceHistory in=null;
        for (var r:all) if (r.getHeight()<=h-WAIT) in=r;
        return in;
    }
    /** Every revision that counted at some time from {@link #WAIT} blocks before {@code h} up to {@code h}. */
    private static List<ServiceHistory> counted(List<ServiceHistory> all,long h) {
        List<ServiceHistory> out=new ArrayList<>();
        var first=counting(all,h-WAIT);
        if (first!=null) out.add(first);
        for (var r:all) if (r.getHeight()>h-2L*WAIT && r.getHeight()<=h-WAIT) out.add(r);
        return out;
    }

    /** The hall's key as the locking script it is paid with on every chain; null while it doesn't take fees under FBSP2V6. */
    static String hallScript(ServiceHistory r) {
        if (!lists(r,Setup.HALL_V6_DID)) return null;
        String key=r.getDealerPubkey();
        if (key==null || !key.matches("0[23][0-9a-fA-F]{64}")) return null;
        String fid=KeyTools.pubkeyToFchAddr(key.toLowerCase(Locale.ROOT));
        return r.getDealer()==null || r.getDealer().equals(fid)?Relay.p2pkh(fid):null;
    }
    static Set<String> hallScripts(List<ServiceHistory> hall,long h) {
        Set<String> out=new LinkedHashSet<>();
        for (var r:counted(hall,h)) { String s=hallScript(r); if (s!=null) out.add(s); }
        return out;
    }
    /** The smallest payment the hall asks for at FCH height {@code h}, or null if it collects nothing in this coin. */
    static Long minimum(List<ServiceHistory> hall,Network n,long h) {
        var r=counting(hall,h);
        if (r==null || hallScript(r)==null) return null;
        var m=params(r).get("feeMinimums");
        String v=m!=null && m.isJsonObject()?text(m.getAsJsonObject(),n.name()):null;
        return v!=null && v.matches("[1-9][0-9]{0,17}")?Long.parseLong(v):null;
    }

    /** The scripts the swap owner may be paid at, never one of the dealer's own addresses. */
    static Set<String> ownerScripts(List<ServiceHistory> dealer,Dealer d,Network n,long h) {
        var revisions=counted(dealer,h);
        // A younger service has nothing earlier that could still apply.
        if (counting(dealer,h-WAIT)==null) revisions.add(0,dealer.get(0));
        Set<String> own=new HashSet<>();
        for (Role role:Role.values()) own.add(Relay.p2pkh(d.fch().address(role)));
        for (var p:d.fch().previousDealers()) own.add(Relay.p2pkh(p.dealer()));
        Set<String> out=new LinkedHashSet<>();
        for (var r:revisions) {
            var to=params(r).get("feeDestinations");
            boolean named=to!=null && to.isJsonObject() && to.getAsJsonObject().has(n.name());
            try {
                String s=named?script(n,text(to.getAsJsonObject(),n.name())):script(Network.FCH,r.getSigner());
                if (!own.contains(s)) out.add(s);
            } catch (RuntimeException unusable) { /* nobody can be paid at an address that isn't one */ }
        }
        return out;
    }
    /** The P2PKH script of an address as it is published: BCH with or without its prefix. */
    static String script(Network n,String address) {
        require(address!=null,"No address");
        String plain=n==Network.BCH && address.startsWith("bitcoincash:")?address.substring(12):address;
        byte[] hash=switch (n) {
            case FCH -> KeyTools.addrToHash160(plain);
            case BCH -> BchHistory.hash160(plain);
            case DOGE -> DogeHistory.hash160(plain);
        };
        // The checksum, version and length are right only if writing the hash gives the same address.
        String fid=KeyTools.hash160ToFchAddr(hash);
        require(RegistrationCheck.address(n,fid).equals(plain),"Not a "+n+" address");
        return Relay.p2pkh(fid);
    }

    /** Network fee terms a payment may have been signed under: today's, and those replaced within {@link #WAIT} blocks. */
    static List<Limits> signedUnder(List<ServiceHistory> dealer,Network n,long h) {
        List<Limits> out=new ArrayList<>();
        for (int i=0;i<dealer.size();i++)
            if (i==dealer.size()-1 || dealer.get(i+1).getHeight()>h-WAIT) out.add(limits(dealer.get(i),n));
        return out;
    }

    /** {@code payee}: the hall's SID for {@code fee}, the dealer's own for {@code ownerfee}. */
    static String digest(String dealer,Network n,String payee,long number,String action) {
        require(Set.of("fee","ownerfee").contains(action) && number>0,"Unknown fee reference");
        return Model.digest("MySwap/1|"+dealer+"|"+n+"|"+payee+"|"+number+"|"+action);
    }
}
