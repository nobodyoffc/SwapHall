package org.freecash.swaphall;

import com.google.gson.JsonObject;
import java.util.*;
import java.util.concurrent.*;
import static org.freecash.swaphall.BchCheck.*;
import static org.freecash.swaphall.Model.*;
import static org.freecash.swaphall.MonitorSources.*;

/** A single monitoring round. Only fixed labels, public tips and timings reach the journal. */
final class BchMonitor {
    // The first source is BCHBlockExplorer or the hall's own node; the field keeps its old name.
    private final Peer book, actor, backup;
    private final String firstTip;
    private final Trace trace;
    private String phase="TIP";

    BchMonitor(Trace trace,Get first,Get second,Get third) { this(trace,BOOK,first,second,third); }
    BchMonitor(Trace trace,String firstRoot,Get first,Get second,Get third) {
        this.trace=trace;
        book=new Peer(BchProviders.name(firstRoot),firstRoot,first);
        firstTip=firstRoot.equals(NODE)?BchNode.TIP:firstRoot.equals(ELECTRUM)?BchElectrum.TIP:BOOK;
        actor=new Peer("ActorForth",ACTOR,second);
        backup=new Peer("Blockchair",CHAIR,third);
    }

    private static final class Invalid extends IllegalArgumentException {
        Invalid(String code) { super(code); }
    }
    private static void valid(boolean ok,String code) {
        if (!ok) throw new Invalid(code);
    }
    private static boolean flag(JsonObject row,String field) {
        var v=row.getAsJsonPrimitive(field);
        valid(v!=null && v.isBoolean(),"INVALID_SYNC_FLAG");
        return v.getAsBoolean();
    }
    private static boolean matches(JsonObject row,String field,String expected) {
        var value=row.getAsJsonPrimitive(field);
        return value!=null && value.isString() && expected.equals(value.getAsString());
    }
    private static long height(JsonObject row,String field) {
        var v=row.getAsJsonPrimitive(field);
        valid(v!=null && v.isNumber(),"INVALID_HEIGHT");
        long value=number(row,field);
        valid(value>=0,"INVALID_HEIGHT");
        return value;
    }
    private static String hash(JsonObject row,String field) {
        var v=row.getAsJsonPrimitive(field);
        valid(v!=null && v.isString() && hex(v.getAsString()),"INVALID_HASH");
        return v.getAsString();
    }

    private static final class Peer {
        final String name,root;
        final Get http;
        final List<Operation> calls=new ArrayList<>();
        int failures;
        long nanos;
        Head tip;
        String issue;
        Peer(String name,String root,Get http) { this.name=name; this.root=root; this.http=http; }

        // A provider can be excluded only after checking identity and parsing a complete tip.
        // Preserve the tip for conflict detection even when it reports synchronization lag.
        private void checkTip(JsonObject reply) throws Exception {
            if (root.equals(BOOK)) {
                var index=reply.getAsJsonObject("blockbook");
                var node=reply.getAsJsonObject("backend");
                valid(matches(index,"coin","Bcash") && matches(node,"chain","main"),"WRONG_NETWORK");
                tip=new Head(height(node,"blocks"),hash(node,"bestBlockHash"));
                long best=height(index,"bestHeight");
                boolean synced=flag(index,"inSync");
                valid(best<=tip.height(),"INDEX_AHEAD_OF_NODE");
                if (!synced) unavailable("INDEX_SYNCING");
                if (best<tip.height()) unavailable("INDEX_BEHIND_NODE");
            } else if (root.equals(ELECTRUM)) {
                var raw=reply.getAsJsonPrimitive("hex");
                valid(raw!=null && raw.isString() && raw.getAsString().matches("[0-9a-fA-F]{160}"),"INVALID_RAW_HEADER");
                tip=new Head(height(reply,"height"),BlockProof.rawHeader(raw.getAsString()).hash());
            } else if (root.equals(ACTOR) || root.equals(NODE)) {
                valid(matches(reply,"chain","main"),"WRONG_NETWORK");
                tip=new Head(height(reply,"blocks"),hash(reply,"bestblockhash"));
                if (flag(reply,"initialblockdownload")) unavailable("INITIAL_BLOCK_DOWNLOAD");
            } else {
                var data=data(reply);
                tip=new Head(height(data,"best_block_height"),hash(data,"best_block_hash"));
                var context=reply.getAsJsonObject("context");
                if (context.has("state")) valid(height(context,"state")>=tip.height(),"BACKUP_INDEX_BEHIND");
            }
        }
        private void unavailable(String code) throws BchProviders.Unavailable {
            issue=code;
            throw new BchProviders.Unavailable(code);
        }
        JsonObject read(String url,String kind) throws Exception {
            long begin=System.nanoTime();
            Http client=http instanceof Http h?h:null;
            BchNode node=http instanceof BchNode n?n:null;
            BchElectrum electrum=http instanceof BchElectrum el?el:null;
            int before=client==null?0:client.attempts();
            String result="OK";
            try {
                var obj=http.read(url);
                valid(obj!=null && !obj.has("error"),"PROVIDER_ERROR");
                if (kind.equals("TIP")) checkTip(obj);
                return obj;
            } catch (Exception e) {
                failures++;
                if (e instanceof Invalid invalid) result=invalid.getMessage();
                else if (client!=null && client.failureCode!=null) result=client.failureCode;
                else if (node!=null && node.failureCode!=null) result=node.failureCode;
                else if (electrum!=null && electrum.failureCode!=null) result=electrum.failureCode;
                else if (e instanceof BchProviders.Unavailable) result=issue==null?"UNAVAILABLE":issue;
                else if (client!=null && client.attempts()==before) result="REQUEST_BUDGET";
                else if (e instanceof java.io.IOException) result="TRANSPORT_ERROR";
                else result="INVALID_"+kind+"_RESPONSE";
                issue=result;
                throw e;
            } finally {
                long elapsed=System.nanoTime()-begin;
                nanos+=elapsed;
                // Hitting a local cap did not send another billable request.
                if (client==null || client.attempts()>before)
                    calls.add(new Operation(name,kind,elapsed/1_000_000,client==null?null:client.lastStatus,result));
            }
        }
        void append(Trace trace) {
            trace.operations.addAll(calls);
            trace.samples.add(new Sample(name,calls.size(),nanos/1_000_000,null,
                    calls.isEmpty()?null:calls.get(calls.size()-1).httpStatus(),tip,failures));
        }
    }

    private static String kind(String url) {
        if (url.equals(CHAIR+"stats") || url.equals(BchNode.TIP) || url.equals(BchElectrum.TIP)) return "TIP";
        if (url.startsWith(ELECTRUM+"header/")) return "HEADER";
        if (url.startsWith(ELECTRUM+"history/")) return "ADDRESS";
        if (url.startsWith(NODE+"hash/")) return "HEADER";
        if (url.startsWith(NODE+"block/")) return "BLOCK";
        if (url.startsWith(BOOK+"block-index/") || url.startsWith(ACTOR+"blockchain/getBlockHeader/")
                || url.startsWith(CHAIR+"dashboards/block/") && url.endsWith("?limit=0")) return "HEADER";
        if (url.startsWith(BOOK+"block/") || url.startsWith(ACTOR+"block/") ||
                url.startsWith(CHAIR+"dashboards/block/")) return "BLOCK";
        if (url.startsWith(ACTOR+"address/") || url.startsWith(CHAIR+"dashboards/address/")) return "ADDRESS";
        return "TRANSACTION";
    }

    private static void compare(Head a,Head b) throws Conflict {
        if (a!=null && b!=null && a.height()==b.height() && !a.equals(b)) throw new Conflict();
    }

    // The lower peer already supplied the hash at this height in its tip response.
    // Obtain independent header evidence from the higher peer. Never use this for WATCH.
    private Head compact(BchProviders pair,Head high,String higher,long lower) throws Exception {
        phase="HEADER";
        if (higher.equals(book.name) && book.root.equals(ELECTRUM)) {
            trace.verification="ELECTRUM_RAW_HEADER";
            var row=pair.get(ELECTRUM,"header/"+lower);
            valid(height(row,"height")==lower,"WRONG_BLOCK_HEIGHT");
            return new Head(lower,BlockProof.rawHeader(row.get("hex").getAsString()).hash());
        }
        if (higher.equals(book.name) && book.root.equals(NODE)) {
            trace.verification="NODE_HEIGHT_HASH";
            var row=pair.get(NODE,"hash/"+lower);
            valid(height(row,"height")==lower,"WRONG_BLOCK_HEIGHT");
            return new Head(lower,hash(row,"hash"));
        }
        if (higher.equals(book.name)) {
            trace.verification="BLOCKBOOK_HEIGHT_HASH";
            return new Head(lower,hash(pair.get(BOOK,"block-index/"+lower),"blockHash"));
        }
        if (higher.equals(backup.name)) {
            trace.verification="BLOCKCHAIR_HEIGHT_HASH";
            var row=pair.chairData("dashboards/block/"+lower+"?limit=0",lower).getAsJsonObject(Long.toString(lower));
            var block=row.getAsJsonObject("block");
            valid(height(block,"id")==lower,"WRONG_BLOCK_HEIGHT");
            return new Head(lower,hash(block,"hash"));
        }
        trace.verification="ACTOR_HEADER_CHAIN";
        Head cursor=high;
        while (cursor.height()>lower) {
            var row=pair.get(ACTOR,"blockchain/getBlockHeader/"+cursor.hash());
            var raw=row.getAsJsonPrimitive("rawHeader");
            valid(raw!=null && raw.isString() && raw.getAsString().matches("[0-9a-fA-F]{160}"),"INVALID_RAW_HEADER");
            byte[] bytes=HexFormat.of().parseHex(raw.getAsString());
            if (!BlockProof.hash(bytes).equals(cursor.hash())) throw new Conflict();
            byte[] parent=new byte[32];
            for (int i=0;i<32;i++) parent[i]=bytes[35-i];
            cursor=new Head(cursor.height()-1,HexFormat.of().formatHex(parent));
        }
        return cursor;
    }

    private record Tip(JsonObject reply,Exception failure) {
        static Tip load(Peer peer,String url) {
            try { return new Tip(peer.read(url,"TIP"),null); }
            catch (Exception e) { return new Tip(null,e); }
        }
        JsonObject get() throws Exception {
            if (failure!=null) throw failure;
            return reply;
        }
        boolean rejected() { return failure!=null && !(failure instanceof BchProviders.Unavailable); }
    }

    Chain read(ExecutorService pool,Head after,Set<String> watches) throws Exception {
        trace.providers=List.of(book.name,actor.name);
        String actorTip=ACTOR+"blockchain/getBlockchainInfo";
        try {
            var tasks=pool.invokeAll(List.<Callable<Tip>>of(()->Tip.load(book,firstTip),()->Tip.load(actor,actorTip)));
            Tip first=tasks.get(0).get(), second=tasks.get(1).get();
            if (first.rejected()) first.get();
            if (second.rejected()) second.get();
            compare(book.tip,actor.tip);
            compare(after,book.tip);
            compare(after,actor.tip);
            valid(first.failure==null || second.failure==null,"BOTH_PRIMARIES_UNAVAILABLE");

            Get transport=url->{
                if (url.equals(firstTip)) return first.get();
                if (url.equals(actorTip)) return second.get();
                Peer peer=url.startsWith(book.root)?book:url.startsWith(ACTOR)?actor:backup;
                phase=kind(url);
                return peer.read(url,phase);
            };
            return BchProviders.verified(book.root,transport,p->{
                trace.providers=p.names();
                trace.gap=null;
                trace.common=null;
                trace.verification=null;
                phase="TIP";
                if (p.chair()) trace.replaced=p.book()?actor.name:book.name;
                var heads=p.heads();
                if (p.chair()) {
                    compare(after,backup.tip);
                    compare(backup.tip,book.tip);
                    compare(backup.tip,actor.tip);
                }
                Head left=heads.get(0),right=heads.get(1);
                trace.verification="EXACT_TIPS";
                Head cutoff=common(left,right,trace,h->{
                    if (after!=null) {
                        trace.verification="FULL_BLOCK";
                        return BchHistory.checkedBlock(p,h,Set.of(),new HashMap<>()).head();
                    }
                    boolean firstHigher=left.height()>right.height();
                    return compact(p,firstHigher?left:right,p.names().get(firstHigher?0:1),h);
                });
                return range(after,cutoff,BchHistory.MAX_BLOCKS,BCH_WINDOWS,
                        (from,end)->new BchHistory(transport,end).readPair(p,from,watches));
            });
        } catch (Exception e) {
            if (e instanceof Lag) trace.verification="GAP_OVER_LIMIT";
            if ("TIP".equals(phase) && e instanceof Conflict) trace.verification="TIP_CONFLICT";
            trace.failedOperation=phase;
            trace.failureCode=diagnosis(e);
            throw e;
        } finally {
            book.append(trace);
            actor.append(trace);
            if (!backup.calls.isEmpty()) backup.append(trace);
        }
    }

    private String diagnosis(Exception error) {
        if (error instanceof Conflict || error instanceof BlockConflict || error instanceof Fork) return "HASH_CONFLICT";
        if (error instanceof Lag) return "PROVIDER_LAG";
        if (error instanceof Behind) return "BEHIND_CHECKPOINT";
        if (error instanceof Invalid invalid) return invalid.getMessage();
        for (Peer peer:List.of(backup,book,actor))
            if (peer.issue!=null && !peer.name.equals(trace.replaced)) return peer.issue;
        // These labels are fixed. Do not forward exception text, URLs, payloads or wallet data.
        return switch (Objects.toString(error.getMessage(),"")) {
            case "Blockchair index behind cutoff" -> "BACKUP_INDEX_BEHIND";
            case "Blockchair rejected request" -> "BACKUP_REJECTED";
            case "BCH block providers disagree","BCH providers disagree on block" -> "BLOCK_DISAGREEMENT";
            case "BCH providers disagree on address history","BCH history and scripts disagree" -> "HISTORY_DISAGREEMENT";
            case "Incomplete BCH block page" -> "INCOMPLETE_BLOCK_PAGE";
            case "Blockbook transaction root mismatch" -> "MERKLE_MISMATCH";
            case "BCH transaction order mismatch" -> "TRANSACTION_ORDER_MISMATCH";
            case "BCH transaction evidence differs" -> "TRANSACTION_DISAGREEMENT";
            default -> "INVALID_"+phase+"_EVIDENCE";
        };
    }
}
