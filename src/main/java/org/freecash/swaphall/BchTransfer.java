package org.freecash.swaphall;

import com.google.gson.*;
import java.util.*;
import static org.freecash.swaphall.BchCheck.*;
import static org.freecash.swaphall.Model.*;

/** Provider-neutral, ordered transaction evidence. Only history scans resolve every prevout. */
record BchTransfer(List<Input> inputs,List<Output> outputs) {
    record Output(long units,String script) {
        Output {
            require(units>=0 && script.length()%2==0 && script.matches("[a-fA-F0-9]*"),"Invalid BCH output");
            script=script.toLowerCase(Locale.ROOT);
        }
    }
    record Input(String id,int index,Output previous) {}
    long total() {
        long sum=0;
        for (Output out:outputs) sum=Math.addExact(sum,out.units);
        return sum;
    }

    static BchTransfer verify(BchProviders p,Head block,String id,JsonObject actorDetail,boolean resolve)
            throws Exception {
        List<BchTransfer> observations=new ArrayList<>();
        if (p.book()) observations.add(read(p,BOOK,block,id,null,resolve));
        if (p.node()) observations.add(node(p,block,id,resolve));
        if (p.electrum()) observations.add(electrum(p,block,id,resolve));
        if (p.actor()) observations.add(read(p,ACTOR,block,id,actorDetail,resolve));
        if (p.chair()) observations.add(read(p,CHAIR,block,id,null,resolve));
        require(observations.size()==2 && observations.get(0).equals(observations.get(1)),
                "BCH transaction evidence differs");
        return observations.get(0);
    }

    private static JsonObject raw(BchProviders p,String provider,String id) throws Exception {
        JsonObject tx=provider.equals(BOOK)?p.get(BOOK,"tx/"+id):
                p.get(ACTOR,"rawtransactions/getRawTransaction/"+id+"?verbose=true");
        require(id.equals(tx.get("txid").getAsString()) && number(tx,"confirmations")>0,
                "Missing or unconfirmed BCH transaction");
        if (tx.has("hex")) require(id.equals(BlockProof.hash(HexFormat.of().parseHex(tx.get("hex").getAsString()))),
                "BCH transaction ID and bytes differ");
        return tx;
    }

    private static Output output(String provider,JsonObject row,int index) {
        if (provider.equals(CHAIR)) {
            require(number(row,"index")==index,"BCH output index mismatch");
            return new Output(number(row,"value"),row.get("script_hex").getAsString());
        }
        require(number(row,"n")==index,"BCH output index mismatch");
        if (provider.equals(BOOK)) return new Output(number(row,"value"),row.get("hex").getAsString());
        return new Output(row.get("value").getAsBigDecimal().movePointRight(8).longValueExact(),
                row.getAsJsonObject("scriptPubKey").get("hex").getAsString());
    }

    // Raw bytes checked against the ID, a Merkle branch to the block's header, raw parents for the coins.
    private static BchTransfer electrum(BchProviders p,Head block,String id,boolean resolve) throws Exception {
        var tx=raw(p,id);
        var proof=p.get(ELECTRUM,"merkle/"+id+"/"+block.height());
        List<String> path=new ArrayList<>();
        for (JsonElement e:proof.getAsJsonArray("merkle")) path.add(e.getAsString());
        var header=BlockProof.rawHeader(p.get(ELECTRUM,"header/"+block.height()).get("hex").getAsString());
        require(number(proof,"block_height")==block.height() && header.hash().equals(block.hash())
                && header.root().equals(BlockProof.branch(id,number(proof,"pos"),path)),
                "BCH transaction not in the block");
        List<Input> inputs=new ArrayList<>();
        Set<String> seen=new HashSet<>();
        long totalInput=0;
        for (var in:tx.inputs()) {
            require(seen.add(in.id()+":"+in.index()),"Invalid BCH prevout");
            Output previous=null;
            if (resolve) {
                var parent=raw(p,in.id());
                require(in.index()<parent.outputs().size(),"Missing BCH prevout");
                previous=parent.outputs().get(in.index());
                totalInput=Math.addExact(totalInput,previous.units);
            }
            inputs.add(new Input(in.id(),in.index(),previous));
        }
        var result=new BchTransfer(List.copyOf(inputs),tx.outputs());
        if (resolve) require(totalInput>=result.total(),"Insufficient input value");
        return result;
    }
    private static BchRawTx raw(BchProviders p,String id) throws Exception {
        byte[] bytes=HexFormat.of().parseHex(p.get(ELECTRUM,"tx/"+id).get("hex").getAsString());
        require(id.equals(BlockProof.hash(bytes)),"BCH transaction ID and bytes differ");
        return BchRawTx.parse(bytes);
    }

    // From the node block already verified against its header: no further request.
    private static BchTransfer node(BchProviders p,Head block,String id,boolean resolve) {
        JsonObject tx=p.nodeTxs.get(id);
        require(tx!=null && id.equals(tx.get("txid").getAsString()) && block.hash().equals(p.nodeBlockOf.get(id)),
                "BCH transaction absent from node block");
        JsonArray vin=tx.getAsJsonArray("vin"),vout=tx.getAsJsonArray("vout");
        List<Output> outputs=new ArrayList<>();
        for (int i=0;i<vout.size();i++) outputs.add(output(NODE,vout.get(i).getAsJsonObject(),i));
        List<Input> inputs=new ArrayList<>();
        Set<String> seen=new HashSet<>();
        long totalInput=0;
        for (int i=0;i<vin.size();i++) {
            var row=vin.get(i).getAsJsonObject();
            String prevId=row.get("txid").getAsString();
            int index=Math.toIntExact(number(row,"vout"));
            require(hex(prevId) && index>=0 && seen.add(prevId+":"+index),"Invalid BCH prevout");
            Output previous=null;
            if (resolve) {
                var coin=row.getAsJsonObject("prevout");
                previous=new Output(coin.get("value").getAsBigDecimal().movePointRight(8).longValueExact(),
                        coin.getAsJsonObject("scriptPubKey").get("hex").getAsString());
                totalInput=Math.addExact(totalInput,previous.units);
            }
            inputs.add(new Input(prevId,index,previous));
        }
        var result=new BchTransfer(List.copyOf(inputs),List.copyOf(outputs));
        if (resolve) require(totalInput>=result.total(),"Insufficient input value");
        return result;
    }

    private static BchTransfer read(BchProviders p,String provider,Head block,String id,
                                    JsonObject detail,boolean resolve) throws Exception {
        boolean chair=provider.equals(CHAIR), book=provider.equals(BOOK);
        JsonObject tx,meta;
        if (chair) {
            tx=p.chairData("dashboards/transactions/"+id,block.height()).getAsJsonObject(id);
            meta=tx.getAsJsonObject("transaction");
            require(id.equals(meta.get("hash").getAsString()) && !meta.get("is_coinbase").getAsBoolean()
                    && number(meta,"block_id")==block.height(),"BCH transaction identity mismatch");
        } else {
            tx=detail==null?raw(p,provider,id):detail;
            meta=tx;
            require(id.equals(tx.get("txid").getAsString()) && number(tx,"confirmations")>0
                    && block.hash().equals(tx.get(book?"blockHash":"blockhash").getAsString())
                    && (!book || number(tx,"blockHeight")==block.height()),"BCH inclusion mismatch");
        }
        JsonArray vin=tx.getAsJsonArray(chair?"inputs":"vin"),vout=tx.getAsJsonArray(chair?"outputs":"vout");
        require(!vin.isEmpty() && !vout.isEmpty(),"Missing BCH inputs or outputs");
        if (chair) require(vin.size()==number(meta,"input_count") && vout.size()==number(meta,"output_count"),
                "Incomplete Blockchair transaction");
        List<Output> outputs=new ArrayList<>();
        for (int i=0;i<vout.size();i++) {
            var row=vout.get(i).getAsJsonObject();
            if (chair) require(id.equals(row.get("transaction_hash").getAsString())
                    && number(row,"block_id")==block.height(),"Incorrect BCH output origin");
            outputs.add(output(provider,row,i));
        }
        List<Input> inputs=new ArrayList<>();
        Set<String> seen=new HashSet<>();
        long totalInput=0;
        for (int i=0;i<vin.size();i++) {
            var row=vin.get(i).getAsJsonObject();
            String prevId=row.get(chair?"transaction_hash":"txid").getAsString();
            // Blockbook omits zero-valued vout in its JSON input records.
            int index=book && !row.has("vout")?0:Math.toIntExact(number(row,chair?"index":"vout"));
            require(hex(prevId) && index>=0 && seen.add(prevId+":"+index),"Invalid BCH prevout");
            if (chair || book) require(number(row,chair?"spending_index":"n")==i,"Invalid BCH input order");
            Output previous=null;
            if (resolve) {
                if (chair) previous=output(provider,row,index);
                else {
                    JsonObject parent=raw(p,provider,prevId);
                    previous=output(provider,parent.getAsJsonArray("vout").get(index).getAsJsonObject(),index);
                    if (book) require(number(row,"value")==previous.units,"BCH input amount mismatch");
                }
                totalInput=Math.addExact(totalInput,previous.units);
            }
            inputs.add(new Input(prevId,index,previous));
        }
        var result=new BchTransfer(List.copyOf(inputs),List.copyOf(outputs));
        long total=result.total();
        if (chair || book) {
            require(total==number(meta,chair?"output_total":"value"),"BCH output total mismatch");
            if (resolve) require(totalInput==number(meta,chair?"input_total":"valueIn"),"BCH input total mismatch");
        }
        if (resolve) require(totalInput>=total,"Insufficient input value");
        return result;
    }
}
