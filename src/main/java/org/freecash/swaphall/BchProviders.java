package org.freecash.swaphall;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.*;
import static org.freecash.swaphall.BchCheck.*;
import static org.freecash.swaphall.Model.*;

/** One pair per observation. Only an explicit availability failure permits one replacement. */
final class BchProviders {
    static final class Unavailable extends IOException {
        Unavailable(String reason) { super(reason); }
    }
    private static final class Outage extends IOException {
        final String provider;
        Outage(String provider,Unavailable cause) { super(cause); this.provider=provider; }
    }

    interface Read<T> { T run(BchProviders p) throws Exception; }
    private final Get transport;
    /** The first source of the pair: BCHBlockExplorer or the hall's own node. */
    private final String first;
    /** Transactions of node blocks read in this round, by ID. */
    final Map<String,JsonObject> nodeTxs=new HashMap<>();
    final Map<String,String> nodeBlockOf=new HashMap<>();
    private final Map<String,JsonObject> cache=new HashMap<>();
    private String unavailable;
    private final Map<String,Integer> attempts=new LinkedHashMap<>();
    int requests;
    Map<String,Integer> requestCounts() { return Map.copyOf(attempts); }

    private BchProviders(String first,Get get) {
        require(first.equals(BOOK) || first.equals(NODE) || first.equals(ELECTRUM),"Unknown first BCH provider");
        this.first=first;
        transport=get;
    }
    static <T> T verified(Get get,Read<T> read) throws Exception { return verified(BOOK,get,read); }
    static <T> T verified(String first,Get get,Read<T> read) throws Exception {
        var p=new BchProviders(first,get);
        try { return read.run(p); }
        catch (Outage e) {
            if (e.provider.equals(CHAIR)) throw e;
            p.unavailable=e.provider;
            p.nodeTxs.clear();
            p.nodeBlockOf.clear();
            // Restart validation of the entire range using the surviving peer and Blockchair.
            // Successful responses belong to this one round only.
            return read.run(p);
        }
    }
    boolean book() { return first.equals(BOOK) && !BOOK.equals(unavailable); }
    boolean node() { return first.equals(NODE) && !NODE.equals(unavailable); }
    boolean electrum() { return first.equals(ELECTRUM) && !ELECTRUM.equals(unavailable); }
    private boolean primary() { return !first.equals(unavailable); }
    boolean actor() { return !ACTOR.equals(unavailable); }
    boolean chair() { return unavailable!=null; }
    static String name(String root) {
        return root.equals(BOOK)?"BCHBlockExplorer":root.equals(NODE)?"BCHN node":root.equals(ELECTRUM)?"Electrum"
                :root.equals(ACTOR)?"ActorForth":"Blockchair";
    }
    List<String> names() {
        return List.of(primary()?name(first):"Blockchair",actor()?"ActorForth":"Blockchair");
    }

    JsonObject get(String root,String path) throws Exception {
        require(!root.equals(unavailable) && (root.equals(first) || root.equals(ACTOR)
                || root.equals(CHAIR) && chair()),"Inactive BCH provider");
        String url=root+path;
        if (cache.containsKey(url)) return cache.get(url);
        requests++;
        String provider=name(root);
        attempts.merge(provider,1,Integer::sum);
        JsonObject row;
        try { row=transport.read(url); }
        catch (Unavailable e) { throw new Outage(root,e); }
        require(row!=null && !row.has("error"),"Missing BCH data");
        cache.put(url,row);
        return row;
    }

    JsonObject chairData(String path,long through) throws Exception {
        JsonObject reply=get(CHAIR,path);
        JsonObject value=data(reply);
        require(number(reply.getAsJsonObject("context"),"state")>=through,"Blockchair index behind cutoff");
        return value;
    }

    Head tip() throws Exception {
        var tips=heads();
        require(tips.get(0).equals(tips.get(1)),"BCH tips differ");
        return tips.get(0);
    }

    List<Head> heads() throws Exception {
        List<Head> tips=new ArrayList<>();
        if (book()) {
            var status=get(BOOK,"");
            var index=status.getAsJsonObject("blockbook");
            var node=status.getAsJsonObject("backend");
            require("Bcash".equals(index.get("coin").getAsString()) && index.get("inSync").getAsBoolean()
                    && "main".equals(node.get("chain").getAsString())
                    && number(index,"bestHeight")==number(node,"blocks"),"BCHBlockExplorer index behind");
            tips.add(new Head(number(node,"blocks"),node.get("bestBlockHash").getAsString()));
        }
        if (node()) {
            var info=get(NODE,"tip");
            require("main".equals(info.get("chain").getAsString()) && !info.get("initialblockdownload").getAsBoolean(),
                    "BCH node syncing");
            tips.add(new Head(number(info,"blocks"),info.get("bestblockhash").getAsString()));
        }
        if (electrum()) {
            var tip=get(ELECTRUM,"tip");
            var raw=BlockProof.rawHeader(tip.get("hex").getAsString());
            tips.add(new Head(number(tip,"height"),raw.hash()));
        }
        if (actor()) {
            var node=get(ACTOR,"blockchain/getBlockchainInfo");
            require("main".equals(node.get("chain").getAsString()) && !node.get("initialblockdownload").getAsBoolean(),
                    "ActorForth node syncing");
            tips.add(new Head(number(node,"blocks"),node.get("bestblockhash").getAsString()));
        }
        if (chair()) {
            var info=data(get(CHAIR,"stats"));
            // Keep each tip in the same slot as names(), including a replacement in slot zero.
            tips.add(primary()?1:0,new Head(number(info,"best_block_height"),info.get("best_block_hash").getAsString()));
        }
        require(tips.size()==2,"Need two BCH tips");
        return List.copyOf(tips);
    }
}
