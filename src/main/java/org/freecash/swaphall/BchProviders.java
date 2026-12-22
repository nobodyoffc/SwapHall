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
    private final Map<String,JsonObject> cache=new HashMap<>();
    private String unavailable;
    private final Map<String,Integer> attempts=new LinkedHashMap<>();
    int requests;
    Map<String,Integer> requestCounts() { return Map.copyOf(attempts); }

    private BchProviders(Get get) { transport=get; }
    static <T> T verified(Get get,Read<T> read) throws Exception {
        var p=new BchProviders(get);
        try { return read.run(p); }
        catch (Outage e) {
            if (e.provider.equals(CHAIR)) throw e;
            p.unavailable=e.provider;
            // Restart validation of the entire range using the surviving peer and Blockchair.
            // Successful responses belong to this one round only.
            return read.run(p);
        }
    }
    boolean book() { return !BOOK.equals(unavailable); }
    boolean actor() { return !ACTOR.equals(unavailable); }
    boolean chair() { return unavailable!=null; }
    List<String> names() {
        return List.of(book()?"BCHBlockExplorer":"Blockchair",actor()?"ActorForth":"Blockchair");
    }

    JsonObject get(String root,String path) throws Exception {
        require(!root.equals(unavailable) && (root.equals(BOOK) || root.equals(ACTOR)
                || root.equals(CHAIR) && chair()),"Inactive BCH provider");
        String url=root+path;
        if (cache.containsKey(url)) return cache.get(url);
        requests++;
        String provider=root.equals(BOOK)?"BCHBlockExplorer":root.equals(ACTOR)?"ActorForth":"Blockchair";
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
        if (actor()) {
            var node=get(ACTOR,"blockchain/getBlockchainInfo");
            require("main".equals(node.get("chain").getAsString()) && !node.get("initialblockdownload").getAsBoolean(),
                    "ActorForth node syncing");
            tips.add(new Head(number(node,"blocks"),node.get("bestblockhash").getAsString()));
        }
        if (chair()) {
            var info=data(get(CHAIR,"stats"));
            // Keep each tip in the same slot as names(), including a replacement in slot zero.
            tips.add(book()?1:0,new Head(number(info,"best_block_height"),info.get("best_block_hash").getAsString()));
        }
        require(tips.size()==2,"Need two BCH tips");
        return List.copyOf(tips);
    }
}
