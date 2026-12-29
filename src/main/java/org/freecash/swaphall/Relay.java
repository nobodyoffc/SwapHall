package org.freecash.swaphall;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import shade.bitcoinj159.core.Transaction;
import shade.bitcoinj159.core.TransactionInput;
import core.crypto.KeyTools;

import static org.freecash.swaphall.Model.*;

/**
 * Relays a dealer's signed settlement after checking it against an order the hall observed:
 * only the dealer key of the sending chain signs, it carries exactly the order's settlement
 * reference as its one data output, and it pays one destination besides any change to the dealer
 * (the Recovery address for a hold). The dealer engine checks the amounts and the customer
 * destination to the unit before it hands the bytes over; the hall's check keeps it from relaying
 * anything that is not a settlement of an order it knows.
 */
final class Relay {
    private Relay() {}

    enum Action { PAY, REFUND, HOLD }

    /** {@code deposit}: on DOGE, the order's payment as first mined, when the chain now holds it under another ID. */
    record Request(Network network, String order, Action action, String rawTx, String deposit) {
        Request(Network network, String order, Action action, String rawTx) { this(network,order,action,rawTx,null); }
    }

    /** What the hall would relay: the transaction ID and the destination output's script. */
    record Checked(String txid, String destination, long amount) {}

    interface Broadcaster { String send(Network network, String raw) throws Exception; }

    static Request parse(com.google.gson.JsonObject json) {
        Set<String> fields=new HashSet<>(json.keySet());
        boolean renamed=fields.remove("deposit");
        require(fields.equals(Set.of("network","order","action","rawTx")),"Unexpected fields");
        for (String key:json.keySet())
            require(json.get(key).isJsonPrimitive() && json.getAsJsonPrimitive(key).isString(),"Expected strings");
        String raw=hexTx(json.get("rawTx").getAsString());
        return new Request(Network.valueOf(json.get("network").getAsString()),json.get("order").getAsString(),
                Action.valueOf(json.get("action").getAsString().toUpperCase(Locale.ROOT)),raw,
                renamed?hexTx(json.get("deposit").getAsString()):null);
    }

    private static String hexTx(String raw) {
        require(raw.matches("([0-9a-f]{2}){60,100000}"),"Invalid transaction hex");
        return raw;
    }

    /** A role's script on either chain: the watch config pairs each role's two addresses by key hash. */
    static String p2pkh(String fid) {
        return "76a914"+HexFormat.of().formatHex(KeyTools.addrToHash160(fid))+"88ac";
    }

    static Checked check(Config config, Event order, Request r) {
        require(order!=null && order.id().equals(r.order()),"Unknown order");
        Dealer dealer=config.dealer(order.sid());
        // A payment pays out on the other chain; a refund or hold returns on the deposit's.
        Network expected=r.action()==Action.PAY?(order.network()==Network.FCH?config.quote():Network.FCH):order.network();
        require(r.network()==expected,"Wrong chain for this settlement");
        Side roles=dealer.fch();
        String dealerScript=p2pkh(roles.dealer());
        byte[] bytes=HexFormat.of().parseHex(r.rawTx());
        String txid=BlockProof.hash(bytes);
        Transaction tx=SignedSpend.decode(txid,r.rawTx());
        require(!tx.isCoinBase() && tx.getInputs().size()<=200,"Unsupported inputs");
        Set<String> spent=new HashSet<>();
        for (TransactionInput in:tx.getInputs()) {
            require(spent.add(in.getOutpoint().toString()),"Repeated input");
            byte[] unlock=in.getScriptBytes();
            require(unlock.length>=36,"Unsupported unlocking script");
            int size=Byte.toUnsignedInt(unlock[0]);
            // ALL: with the fork ID on FCH and BCH, and the plain form on DOGE, which has none.
            require(size>=9 && size<=73 && unlock.length==size+35 && unlock[size+1]==33
                            && unlock[size]==(r.network()==Network.DOGE?0x01:0x41),
                    "Require one signature with fork ID and one compressed key per input");
            String key=HexFormat.of().formatHex(Arrays.copyOfRange(unlock,size+2,unlock.length));
            require(SignedSpend.script(key).equals(dealerScript),"An input is not signed by the dealer key");
        }
        String reference="6a40"+HexFormat.of().formatHex(
                order.marker(r.action().name().toLowerCase(Locale.ROOT)).getBytes(StandardCharsets.US_ASCII));
        int data=0;
        List<SignedSpend.Output> payees=new ArrayList<>();
        for (SignedSpend.Output out:SignedSpend.outputs(tx)) {
            if (out.script().startsWith("6a")) {
                require(out.script().equals(reference) && out.amount()==0,"Not this order's settlement reference");
                data++;
            } else {
                require(out.script().matches("76a914[0-9a-f]{40}88ac")
                        && out.amount()>=dealer.side(r.network()).minOutput(),
                        "Unsupported or dust output");
                if (!out.script().equals(dealerScript)) payees.add(out);
            }
        }
        require(data==1 && payees.size()==1,"Expect one reference and one destination besides change");
        SignedSpend.Output payee=payees.get(0);
        if (r.action()==Action.HOLD)
            require(payee.script().equals(p2pkh(roles.recovery())),"A hold must pay the Recovery address");
        else require(!payee.script().equals(p2pkh(roles.recovery()))
                && !payee.script().equals(p2pkh(roles.vault())),"A settlement cannot pay the vault or Recovery");
        return new Checked(txid,payee.script(),payee.amount());
    }

    /** Checks, relays and appends the outcome to the relay log. The reply ID must be the transaction's. */
    static Map<String,Object> relay(Config config, Event order, Request r, Broadcaster broadcaster, Path log) throws Exception {
        Checked c=check(config,order,r);
        String reply;
        String error=null;
        try {
            reply=broadcaster.send(r.network(),r.rawTx());
            if (!c.txid().equals(reply)) { error="Broadcast reply was not the transaction ID"; reply=null; }
        } catch (Exception e) {
            reply=null;
            error="Broadcast failed";
        }
        Map<String,Object> record=new LinkedHashMap<>();
        record.put("time",System.currentTimeMillis()/1000);
        record.put("order",r.order());
        record.put("action",r.action().name());
        record.put("network",r.network().name());
        record.put("txid",c.txid());
        record.put("amount",c.amount());
        record.put("relayed",reply!=null);
        if (error!=null) record.put("error",error);
        Files.writeString(log,JSON.toJson(record)+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND,
                StandardOpenOption.SYNC);
        return record;
    }
}
