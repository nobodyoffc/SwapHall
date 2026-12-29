package org.freecash.swaphall;

import com.google.gson.*;
import core.crypto.Bech32Address;
import core.crypto.KeyTools;
import java.util.*;
import static org.freecash.swaphall.BchCheck.*;
import static org.freecash.swaphall.Model.*;

/** Small, fixed historical windows and complete address histories only. */
final class BchHistory implements Source {
    static final int MAX_BLOCKS=3;
    private final Get get;
    private final long through;
    private List<String> providers=List.of();
    List<String> providers() { return providers; }
    BchHistory(Get get,long through) { this.get=get; this.through=through; }

    record Header(Head head,String previous,long time,List<String> ids) {}
    static Header header(JsonObject b,long height) {
        Head head=new Head(number(b,"height"),b.get("hash").getAsString());
        String previous=b.get("previousblockhash").getAsString();
        String root=b.get("merkleroot").getAsString();
        long time=number(b,"time");
        List<String> ids=new ArrayList<>();
        for (JsonElement item:b.getAsJsonArray("tx")) {
            String id=item.getAsString();
            require(hex(id),"Invalid BCH transaction ID");
            ids.add(id);
        }
        require(head.height()==height && b.get("isMainChain").getAsBoolean()
                && number(b,"confirmations")>0 && ids.size()==number(b,"nTx")
                && root.equals(BlockProof.root(ids))
                && head.hash().equals(BlockProof.header(b.get("versionHex").getAsString(),previous,root,time,
                        Long.parseUnsignedLong(b.get("bits").getAsString(),16),number(b,"nonce"))),
                "Invalid BCH header or transaction list");
        return new Header(head,previous,time,List.copyOf(ids));
    }

    static Header checkedBlock(BchProviders p,long height,Set<String> watches,
                               Map<String,Set<String>> hits) throws Exception {
        Header result=null;
        if (p.book()) result=bookBlock(p,height,watches,hits);
        if (p.node()) result=nodeBlock(p,height,watches,hits);
        if (p.actor()) {
            Header other=header(p.get(ACTOR,"block/detailsByHeight/"+height),height);
            if (result!=null && !result.head().equals(other.head())) throw new BlockConflict();
            require(result==null || result.equals(other),"BCH block providers disagree");
            result=other;
        }
        if (p.electrum()) {
            // Electrum supplies the raw header only; ActorForth's transaction list is proven against it.
            require(p.actor() && result!=null,"Electrum needs ActorForth's block");
            var raw=BlockProof.rawHeader(p.get(ELECTRUM,"header/"+height).get("hex").getAsString());
            if (!raw.hash().equals(result.head().hash())) throw new BlockConflict();
            require(raw.parent().equals(result.previous()) && raw.root().equals(BlockProof.root(result.ids()))
                    && raw.time()==result.time(),"BCH providers disagree on block");
        }
        if (p.chair()) {
            JsonObject row=p.chairData("dashboards/block/"+height,height).getAsJsonObject(Long.toString(height));
            JsonObject block=row.getAsJsonObject("block");
            if (number(block,"id")==height && hex(block.get("hash").getAsString())
                    && !result.head.hash().equals(block.get("hash").getAsString())) throw new BlockConflict();
            require(number(block,"id")==height && result.head.hash().equals(block.get("hash").getAsString())
                    && number(block,"transaction_count")==result.ids.size(),"BCH providers disagree on block");
            if (row.has("transactions")) {
                var ids=row.getAsJsonArray("transactions");
                require(ids.size()<=result.ids.size(),"Extra Blockchair transactions");
                for (int i=0;i<ids.size();i++)
                    require(ids.get(i).getAsString().equals(result.ids.get(i)),"BCH transaction order mismatch");
            }
        }
        return result;
    }

    // One block lookup covers all watched addresses. No list of dealer addresses goes to Blockbook.
    private static Header bookBlock(BchProviders p,long height,Set<String> watches,Map<String,Set<String>> hits)
            throws Exception {
        JsonObject first=p.get(BOOK,"block/"+height);
        Head head=new Head(number(first,"height"),first.get("hash").getAsString());
        String previous=first.get("previousBlockHash").getAsString(),root=first.get("merkleRoot").getAsString();
        long time=number(first,"time"),count=number(first,"txCount"),pages=number(first,"totalPages");
        require(head.height()==height && number(first,"confirmations")>0 && count>0 && pages>0 && pages<=12
                && head.hash().equals(BlockProof.header(String.format(Locale.ROOT,"%08x",
                   (int)number(first,"version")),previous,root,time,Long.parseUnsignedLong(
                   first.get("bits").getAsString(),16),number(first,"nonce"))),"Invalid Blockbook header");
        List<String> ids=new ArrayList<>();
        for (int page=1;page<=pages;page++) {
            JsonObject b=page==1?first:p.get(BOOK,"block/"+height+"?page="+page);
            var txs=b.getAsJsonArray("txs");
            require(number(b,"page")==page && number(b,"totalPages")==pages && count==number(b,"txCount")
                    && head.hash().equals(b.get("hash").getAsString()) && !txs.isEmpty(),"Incomplete BCH block page");
            for (JsonElement item:txs) {
                var tx=item.getAsJsonObject();
                String id=tx.get("txid").getAsString();
                require(hex(id) && number(tx,"blockHeight")==height && head.hash().equals(tx.get("blockHash").getAsString()),
                        "Blockbook transaction on different block");
                ids.add(id);
                for (String side:List.of("vin","vout")) {
                    var entries=tx.getAsJsonArray(side);
                    require(!entries.isEmpty(),"Missing BCH transaction legs");
                    for (JsonElement entry:entries) {
                        var leg=entry.getAsJsonObject();
                        if (!leg.get("isAddress").getAsBoolean()) continue;
                        var addresses=leg.getAsJsonArray("addresses");
                        require(!addresses.isEmpty(),"Missing BCH address");
                        for (JsonElement a:addresses) {
                            String address=a.getAsString();
                            if (address.startsWith("bitcoincash:")) address=address.substring(12);
                            if (watches.contains(address)) hits.computeIfAbsent(address,k->new HashSet<>()).add(id);
                        }
                    }
                }
            }
        }
        require(ids.size()==count && root.equals(BlockProof.root(ids)),"Blockbook transaction root mismatch");
        return new Header(head,previous,time,List.copyOf(ids));
    }

    // The node's verbosity-3 block: every transaction with its bytes, and every input with the coin
    // it spends. One block read covers all watched addresses; no address list leaves the hall.
    private static Header nodeBlock(BchProviders p,long height,Set<String> watches,Map<String,Set<String>> hits)
            throws Exception {
        JsonObject b=p.get(NODE,"block/"+height);
        Head head=new Head(number(b,"height"),b.get("hash").getAsString());
        String previous=b.get("previousblockhash").getAsString(),root=b.get("merkleroot").getAsString();
        long time=number(b,"time");
        // A block off the active chain reports confirmations -1.
        require(head.height()==height && number(b,"confirmations")>0
                && head.hash().equals(BlockProof.header(b.get("versionHex").getAsString(),previous,root,time,
                   Long.parseUnsignedLong(b.get("bits").getAsString(),16),number(b,"nonce"))),"Invalid BCH node header");
        var txs=b.getAsJsonArray("tx");
        require(txs.size()==number(b,"nTx") && !txs.isEmpty(),"Incomplete BCH node block");
        List<String> ids=new ArrayList<>();
        for (int pos=0;pos<txs.size();pos++) {
            var tx=txs.get(pos).getAsJsonObject();
            String id=tx.get("txid").getAsString();
            require(hex(id) && id.equals(BlockProof.hash(HexFormat.of().parseHex(tx.get("hex").getAsString()))),
                    "BCH transaction ID and bytes differ");
            ids.add(id);
            require(p.nodeTxs.put(id,tx)==null,"Duplicate BCH transaction");
            p.nodeBlockOf.put(id,head.hash());
            Set<String> scripts=new HashSet<>();
            for (JsonElement entry:tx.getAsJsonArray("vout"))
                scripts.add(entry.getAsJsonObject().getAsJsonObject("scriptPubKey").get("hex").getAsString());
            var vin=tx.getAsJsonArray("vin");
            require(!vin.isEmpty() && !tx.getAsJsonArray("vout").isEmpty(),"Missing BCH transaction legs");
            for (JsonElement entry:vin) {
                var leg=entry.getAsJsonObject();
                if (pos==0) { require(leg.has("coinbase"),"BCH coinbase out of place"); continue; }
                require(!leg.has("coinbase") && leg.has("prevout"),"Missing BCH prevout");
                scripts.add(leg.getAsJsonObject("prevout").getAsJsonObject("scriptPubKey").get("hex").getAsString());
            }
            for (String script:scripts) {
                String s=script.toLowerCase(Locale.ROOT);
                if (!s.matches("76a914[0-9a-f]{40}88ac")) continue;
                String address=KeyTools.hash160ToBchBech32Addr(HexFormat.of().parseHex(s.substring(6,46)));
                if (watches.contains(address)) hits.computeIfAbsent(address,k->new HashSet<>()).add(id);
            }
        }
        require(root.equals(BlockProof.root(ids)),"BCH node transaction root mismatch");
        return new Header(head,previous,time,List.copyOf(ids));
    }

    static void validateAddress(String address) {
        require(address.matches("q[0-9a-z]{41}"),"Use lowercase BCH mainnet P2PKH CashAddr without prefix");
        byte[] decoded=Bech32Address.fromWords(Bech32Address.decode("bitcoincash:"+address).words);
        require(decoded.length==21 && decoded[0]==0 && address.equals(
                KeyTools.hash160ToBchBech32Addr(Arrays.copyOfRange(decoded,1,21))),"Invalid CashAddr");
    }

    @Override public Window read(Head after,Set<String> addresses) throws Exception {
        require(!addresses.isEmpty() && through>=after.height() && through-after.height()<=MAX_BLOCKS,
                "Invalid BCH scan range");
        addresses.forEach(BchHistory::validateAddress);
        providers=List.of();
        return BchProviders.verified(get,p->{
            Window w=readPair(p,after,addresses);
            providers=p.names();
            return w;
        });
    }

    Window readPair(BchProviders p,Head after,Set<String> addresses) throws Exception {
        Map<String,Set<String>> hits=new HashMap<>();
        if (through==after.height()) {
            if (!after.equals(checkedBlock(p,through,addresses,hits).head)) throw new Fork();
            return new Window(after,after,List.of());
        }

        Map<String,Header> blocks=new HashMap<>();
        List<Header> headers=new ArrayList<>();
        Head previous=after;
        for (long i=after.height(); i<through;) {
            Header b=checkedBlock(p,++i,addresses,hits);
            if (!previous.hash().equals(b.previous)) throw new Fork();
            previous=b.head;
            headers.add(b);
            for (String id:b.ids) require(blocks.put(id,b)==null,"Duplicate BCH transaction");
        }
        Map<String,Set<String>> claims=new TreeMap<>();
        Map<String,JsonObject> details=new HashMap<>();
        for (String address:new TreeSet<>(addresses)) {
            Set<String> ids=p.book() || p.node()?hits.getOrDefault(address,Set.of())
                    :p.electrum()?electrumIds(p,address,blocks):chairIds(p,address,blocks.keySet());
            if (p.actor()) {
                var actor=actorRows(p.get(ACTOR,"address/transactions/bitcoincash:"+address),address,blocks);
                require(ids.equals(actor.keySet()),"BCH providers disagree on address history");
                for (var item:actor.entrySet()) {
                    var previousRow=details.putIfAbsent(item.getKey(),item.getValue());
                    require(previousRow==null || previousRow.get("vin").equals(item.getValue().get("vin"))
                            && previousRow.get("vout").equals(item.getValue().get("vout")),
                            "ActorForth supplied conflicting transaction details");
                }
            } else require(ids.equals(chairIds(p,address,blocks.keySet())),"BCH providers disagree on address history");
            for (String id:ids) claims.computeIfAbsent(id,k->new HashSet<>()).add(address);
        }
        List<Frame> frames=new ArrayList<>();
        for (Header block:headers) {
            List<Movement> moves=new ArrayList<>();
            for (int pos=0;pos<block.ids.size();pos++) {
                String txid=block.ids.get(pos);
                if (!claims.containsKey(txid)) continue;
                require(pos>0,"BCH mining reward needs review");
                var tx=BchTransfer.verify(p,block.head,txid,details.get(txid),true);
                List<Leg> credits=new ArrayList<>(),debits=new ArrayList<>();
                for (int i=0;i<tx.outputs().size();i++) {
                    var out=tx.outputs().get(i);
                    watch(credits,addresses,i,out.script(),out.units());
                }
                for (int i=0;i<tx.inputs().size();i++) {
                    var out=tx.inputs().get(i).previous();
                    watch(debits,addresses,i,out.script(),out.units());
                }
                Set<String> actual=new HashSet<>();
                for (Leg l:credits) actual.add(l.address());
                for (Leg l:debits) actual.add(l.address());
                require(actual.equals(claims.get(txid)),"BCH history and scripts disagree");
                moves.add(new Movement(txid,pos,debits,credits));
            }
            frames.add(new Frame(block.head,block.previous,block.time,moves));
        }
        Window w=new Window(after,previous,frames);
        w.verify(after);
        return w;
    }

    static byte[] hash160(String address) {
        return Arrays.copyOfRange(Bech32Address.fromWords(Bech32Address.decode("bitcoincash:"+address).words),1,21);
    }

    /** The Electrum script hash of a P2PKH CashAddr: SHA-256 of the output script, reversed. */
    static String scriptHash(String address) throws Exception {
        byte[] script=HexFormat.of().parseHex("76a914"+HexFormat.of().formatHex(hash160(address))+"88ac");
        byte[] h=java.security.MessageDigest.getInstance("SHA-256").digest(script);
        for (int i=0,j=h.length-1;i<j;i++,j--) { byte t=h[i]; h[i]=h[j]; h[j]=t; }
        return HexFormat.of().formatHex(h);
    }

    // Confirmed history entries in the scanned blocks. Unconfirmed entries (height 0 or -1) are skipped.
    private Set<String> electrumIds(BchProviders p,String address,Map<String,Header> blocks) throws Exception {
        var history=p.get(ELECTRUM,"history/"+scriptHash(address)).getAsJsonArray("history");
        Set<String> ids=new HashSet<>();
        Set<Long> heights=new HashSet<>();
        for (Header b:blocks.values()) heights.add(b.head.height());
        for (JsonElement item:history) {
            var row=item.getAsJsonObject();
            String id=row.get("tx_hash").getAsString();
            long height=number(row,"height");
            require(hex(id),"Invalid Electrum history");
            if (height<=0) continue;
            Header b=blocks.get(id);
            if (b==null) {
                require(!heights.contains(height),"BCH transaction absent from claimed block");
                continue;
            }
            require(b.head.height()==height && ids.add(id),"BCH transaction on different branch");
        }
        return ids;
    }

    private Set<String> chairIds(BchProviders p,String address,Set<String> inRange) throws Exception {
        JsonObject all=p.chairData("dashboards/address/"+address+"?limit=100",through);
        JsonObject row=all.getAsJsonObject(all.has(address)?address:"bitcoincash:"+address);
        JsonArray txs=row.getAsJsonArray("transactions");
        require(txs.size()<=100 && txs.size()==number(row.getAsJsonObject("address"),"transaction_count"),
                "Incomplete Blockchair address history");
        Set<String> ids=new HashSet<>();
        for (JsonElement tx:txs)
            require(hex(tx.getAsString()) && ids.add(tx.getAsString()),"Invalid address history");
        ids.retainAll(inRange);
        return ids;
    }

    // ActorForth returns [transaction, HTTP status] for each entry, including pending entries.
    static Map<String,JsonObject> actorRows(JsonObject row,String address,Map<String,Header> blocks) {
        require(("bitcoincash:"+address).equals(row.get("cashAddress").getAsString())
                && number(row,"currentPage")==0 && number(row,"pagesTotal")==0,
                "Incomplete ActorForth address history");
        Map<String,JsonObject> result=new HashMap<>();
        Set<String> seen=new HashSet<>();
        for (JsonElement item:row.getAsJsonArray("txs")) {
            JsonArray pair=item.getAsJsonArray();
            require(pair.size()==2 && pair.get(1).getAsBigDecimal().intValueExact()==200,
                    "Failed ActorForth history item");
            JsonObject tx=pair.get(0).getAsJsonObject();
            String id=tx.get("txid").getAsString();
            require(hex(id) && seen.add(id),"Invalid ActorForth transaction");
            Header b=blocks.get(id);
            if (b==null) {
                if (tx.has("blockheight")) {
                    long height=number(tx,"blockheight");
                    require(blocks.values().stream().noneMatch(v->v.head.height()==height),
                            "BCH transaction absent from claimed block");
                }
                continue;
            }
            require(number(tx,"blockheight")==b.head.height() && b.head.hash().equals(tx.get("blockhash").getAsString())
                    && number(tx,"confirmations")>0,"BCH transaction on different branch");
            result.put(id,tx);
        }
        return result;
    }

    private static void watch(List<Leg> legs,Set<String> watches,int index,String script,long units) {
        require(script.matches("(?i)([0-9a-f]{2})*+"),"Invalid BCH script");
        if (!script.matches("(?i)76a914[0-9a-f]{40}88ac")) return;
        String address=KeyTools.hash160ToBchBech32Addr(HexFormat.of().parseHex(script.substring(6,46)));
        if (watches.contains(address)) legs.add(new Leg(index,address,units));
    }
}
