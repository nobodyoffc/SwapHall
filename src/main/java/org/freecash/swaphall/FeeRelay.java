package org.freecash.swaphall;

import java.nio.file.*;
import java.util.*;
import com.google.gson.JsonObject;
import shade.bitcoinj159.core.*;

import static org.freecash.swaphall.Model.*;

/** Checks and relays a dealer's fee payment (FBSP2V6, "Relaying a fee payment"). It never touches an order. */
final class FeeRelay {
    private FeeRelay() {}
    static final Set<String> ACTIONS=Set.of("fee","ownerfee");

    /** Not read far enough to judge: the dealer sends the same record later. */
    static final class Later extends Exception { Later(String message) { super(message); } }

    record Request(Network network,String order,String dealer,String payee,long number,String action,String rawTx) {
        boolean hall() { return action.equals("fee"); }
    }
    /** {@code mined}: the same payment is in a block already, under this or, on DOGE, another ID. */
    record Checked(String txid,long hallAmount,long ownerAmount,long networkFee,String mined) {}

    static boolean names(JsonObject json) {
        var a=json.get("action");
        return a!=null && a.isJsonPrimitive() && ACTIONS.contains(a.getAsString());
    }
    static Request parse(JsonObject json) {
        require(json.keySet().equals(Set.of("network","order","action","rawTx")),"Unexpected fields");
        for (String k:json.keySet()) require(json.get(k).isJsonPrimitive() && json.getAsJsonPrimitive(k).isString(),"Expected strings");
        String order=json.get("order").getAsString(), raw=json.get("rawTx").getAsString(), action=json.get("action").getAsString();
        Network n=Network.valueOf(json.get("network").getAsString());
        String[] p=order.split("\\|",-1);
        require(p.length==4 && hex(p[0]) && p[1].equals(n.name()) && hex(p[2]) && p[3].matches("[1-9][0-9]{0,8}"),"Invalid fee payment");
        require(raw.matches("([0-9a-f]{2}){60,100000}"),"Invalid transaction hex");
        require(action.equals("fee") || p[2].equals(p[0]),"An owner's payment names the dealer");
        return new Request(n,order,p[0],p[2],Long.parseLong(p[3]),action,raw);
    }

    static Checked check(FeeBook book,String sid,Request r) throws Exception {
        require(r.dealer().equals(sid),"Another dealer's payment");
        var config=book.config();
        require(config.networks().contains(r.network()),"Not a chain of this pair");
        Dealer d=config.dealer(sid);
        var s=book.snapshot();
        if (s==null) throw new Later("Fees not read yet");
        var account=s.dealers().get(sid);
        var left=account.left().get(r.network());
        // A block that came after the last computation may hold what is missing here.
        boolean certain=s.certain() && s.tips().equals(book.ledger().status().tips());
        require(!r.hall() || left.next().containsKey(r.payee()),"The dealer never named this hall");

        byte[] bytes=HexFormat.of().parseHex(r.rawTx());
        String txid=BlockProof.hash(bytes), own=Relay.p2pkh(d.fch().dealer());
        Transaction tx=SignedSpend.decode(txid,r.rawTx());
        require(!tx.isCoinBase() && tx.getInputs().size()<=200,"Unsupported inputs");

        // The outputs, in their order: the hall, the owner, the change, the reference.
        var outs=new ArrayDeque<>(SignedSpend.outputs(tx));
        var reference=outs.removeLast();
        require(reference.amount()==0 && reference.script().equals(referenceScript(FeeTerms.digest(sid,r.network(),r.payee(),r.number(),r.action()))),
                "Not this payment's reference");
        long fch=s.tips().fch().height(), hall=0, owner=0;
        int count=outs.size();
        if (r.hall()) {
            var o=outs.poll();
            require(o!=null && FeeTerms.hallScripts(s.halls().get(r.payee()),fch).contains(o.script()),"The hall is not paid at its address");
            hall=o.amount();
        }
        var change=outs.peekLast();
        if (change!=null && change.script().equals(own)) outs.removeLast();
        if (!outs.isEmpty()) {
            var o=outs.poll();
            require(FeeTerms.ownerScripts(account.revisions(),d,r.network(),fch).contains(o.script()),"The owner is not paid at the published address");
            owner=o.amount();
            require(outs.isEmpty(),"Unexpected outputs");
        } else require(r.hall(),"Nobody is paid");

        long in=coins(book,d,r.network(),tx,own,txid);
        long fee=Math.subtractExact(in,SignedSpend.outputs(tx).stream().mapToLong(SignedSpend.Output::amount).reduce(0,Math::addExact));
        int inputs=tx.getInputs().size();
        require(FeeTerms.signedUnder(account.revisions(),r.network(),fch).stream().anyMatch(l->
                fee==Side.fee(r.network(),l.feeRate(),inputs,count)
                        && SignedSpend.outputs(tx).stream().limit(count).allMatch(o->o.amount()>=l.minOutput())),
                "Wrong network fee or an output below the minimum");

        // Sent again after it was mined: the answer is the same as the first time.
        String mined=mined(book,r.network(),tx,txid,bytes);
        if (mined!=null) return new Checked(txid,hall,owner,fee,mined);
        long next=r.hall()?left.next().get(r.payee()):left.nextOwner();
        if (r.number()!=next) {
            // The dealer may have seen the block with its last payment before the hall did.
            if (r.number()==next+1 || !certain && r.number()>next) throw new Later("Earlier payments not read yet");
            require(false,"Payment number "+next+" is next");
        }
        within(r.hall()?hall:0,r.hall()?left.halls().get(r.payee()):0,r.hall()?left.openHalls().get(r.payee()):0,certain);
        within(owner==0?0:Math.addExact(owner,fee),left.owner(),left.openOwner(),certain);
        return new Checked(txid,hall,owner,fee,null);
    }
    private static void within(long amount,long left,long open,boolean certain) throws Later {
        if (amount==0 || amount<=left) return;
        if (!certain || amount<=open) throw new Later("The swaps behind this fee are not all read yet");
        throw new IllegalArgumentException("More than was earned and not paid yet");
    }

    /** What the inputs are worth: each one a mined coin of the dealer, not spent before, with its signature. */
    private static long coins(FeeBook book,Dealer d,Network n,Transaction tx,String own,String txid) throws Exception {
        Set<String> seen=new HashSet<>();
        String address=d.side(n).dealer();
        long sum=0;
        for (int i=0;i<tx.getInputs().size();i++) {
            var in=tx.getInput(i);
            String id=in.getOutpoint().getHash().toString();
            long index=in.getOutpoint().getIndex();
            require(index<=100_000 && seen.add(id+":"+index),"Repeated input");
            byte[] unlock=in.getScriptBytes();
            require(unlock.length>=36,"Unsupported unlocking script");
            int size=Byte.toUnsignedInt(unlock[0]), all=n==Network.DOGE?0x01:0x41;
            require(size>=9 && size<=73 && unlock.length==size+35 && unlock[size+1]==33 && unlock[size]==all,
                    "Require one signature and one compressed key per input");
            byte[] key=Arrays.copyOfRange(unlock,size+2,unlock.length);
            require(SignedSpend.script(HexFormat.of().formatHex(key)).equals(own),"An input is not signed by the dealer key");
            long units;
            var known=book.ledger().credit(n,id,(int)index);
            if (known!=null) {
                require(known.address().equals(address),"An input is not a coin of the dealer");
                units=known.amount();
            } else {
                // A coin from before the hall's first block, or one it has not seen mined.
                byte[] raw;
                boolean mined;
                try (var source=book.source()) { raw=source.tx(n,id); mined=source.mined(n,id,address); }
                catch (Exception e) { throw new Later("An input could not be read"); }
                require(BlockProof.hash(raw).equals(id),"Transaction ID and bytes differ");
                if (!mined) throw new Later("An input is not in a block yet");
                var parents=RawTx.parse(raw,n==Network.BCH).outputs();
                require(index<parents.size() && parents.get((int)index).script().equals(own),"An input is not a coin of the dealer");
                units=parents.get((int)index).units();
            }
            byte[] script=HexFormat.of().parseHex(own);
            byte[] hash=n==Network.DOGE?tx.hashForSignature(i,script,(byte)0x01).getBytes()
                    :tx.hashForWitnessSignature(i,script,Coin.valueOf(units),(byte)0x41).getBytes();
            require(SignedSpend.valid(hash,key,Arrays.copyOfRange(unlock,1,size)),"Invalid input signature");
            sum=Math.addExact(sum,units);
        }
        return sum;
    }

    /** The ID this very payment is mined under, or null. Refuses one whose coin another payment has spent. */
    private static String mined(FeeBook book,Network n,Transaction tx,String txid,byte[] bytes) throws Exception {
        for (var in:tx.getInputs()) {
            String by=book.spender(n,in.getOutpoint().getHash()+":"+in.getOutpoint().getIndex());
            if (by==null) continue;
            if (by.equals(txid)) return txid;
            String print=n==Network.DOGE?book.ledger().print(by):null;
            require(print!=null && print.equals(RawTx.print(bytes)),"A coin is spent already");
            return by;
        }
        return null;
    }

    static Map<String,Object> relay(FeeBook book,String sid,Request r,Relay.Broadcaster broadcaster,Path log) throws Exception {
        var c=check(book,sid,r);
        String error=null;
        boolean relayed=c.mined()!=null;
        if (!relayed) {
            try {
                relayed=c.txid().equals(broadcaster.send(r.network(),r.rawTx()));
                if (!relayed) error="Broadcast reply was not the transaction ID";
            } catch (Exception e) { error="Broadcast failed"; }
        }
        Map<String,Object> record=new LinkedHashMap<>();
        record.put("time",System.currentTimeMillis()/1000);
        record.put("order",r.order());
        record.put("action",r.action().toUpperCase(Locale.ROOT));
        record.put("network",r.network().name());
        record.put("txid",c.txid());
        record.put("amount",c.hallAmount());
        record.put("ownerAmount",c.ownerAmount());
        record.put("relayed",relayed);
        if (c.mined()!=null) record.put("mined",c.mined());
        if (error!=null) record.put("error",error);
        Files.writeString(log,JSON.toJson(record)+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND,StandardOpenOption.SYNC);
        return record;
    }
}
