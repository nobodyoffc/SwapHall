package org.freecash.swaphall;

import com.google.gson.JsonElement;
import core.crypto.KeyTools;
import java.io.IOException;
import java.util.*;
import static org.freecash.swaphall.BchCheck.*;
import static org.freecash.swaphall.Model.*;
import static org.freecash.swaphall.MonitorSources.*;

/**
 * DOGE through two operators' Electrum servers. Headers and address histories must be the same from
 * both. Every transaction is checked by its hash, and its place by a Merkle branch up to the header.
 * What one operator could still do is leave something out, which the other one shows.
 */
final class DogeHistory implements Source {
    /** Blocks read together while catching up: about an hour of DOGE. */
    static final int MAX_BLOCKS=60;
    /** A block both operators gave on 2026-12-29: a server without it is for another chain. */
    static final long CHECK_HEIGHT=6_000_000;
    static final String CHECK_HASH="7af46caeb390c15e5d92b4aa58854b55351b43fe5fc714e359b31d0ce019a187";
    record Operator(String name,List<String> servers) {}
    /** aftrek signs its own certificate: the same one seen from two networks on 2026-12-30, valid until 2028-03-02. */
    static final List<Operator> DEFAULT=List.of(
            new Operator("stackwallet",List.of("dogecoin.stackwallet.com:50022")),
            new Operator("aftrek",List.of("doge.aftrek.org:50002#c369d1166d127a71d592257526a5cb32025a4e897f046689b978d527d296d29f")));

    /**
     * DOGE_ELECTRUM_SERVERS: unset or "default", or two to four operators, the third and fourth standing in
     * for one that fails. A semicolon separates operators and a comma one operator's servers:
     * {@code host:port,host:port;host:port;host:port#HASH}.
     */
    static List<Operator> operators(String setting) {
        if (setting==null || setting.isBlank() || setting.trim().equals("default")) return DEFAULT;
        String[] parts=setting.split(";",-1);
        require(parts.length>=2 && parts.length<=4,"DOGE_ELECTRUM_SERVERS needs two to four operators, separated by semicolons");
        List<Operator> out=new ArrayList<>();
        Set<String> all=new HashSet<>();
        for (int i=0;i<parts.length;i++) {
            var servers=Arrays.stream(parts[i].split(",")).map(String::trim).filter(s->!s.isEmpty()).toList();
            // One host is one operator, whatever its port or certificate.
            Set<String> hosts=new HashSet<>();
            for (String s:servers) hosts.add(s.replaceAll(":.*",""));
            require(!servers.isEmpty() && hosts.stream().allMatch(all::add),"The DOGE operators need servers of their own");
            out.add(new Operator("doge-"+(i+1),servers));
        }
        return List.copyOf(out);
    }
    static BchElectrum open(Operator o,int limit) {
        return new BchElectrum(o.servers(),BchElectrum.TLS,limit,CHECK_HEIGHT,CHECK_HASH,true);
    }

    private final BchElectrum a,b;
    private final long through;
    DogeHistory(BchElectrum a,BchElectrum b,long through) { this.a=a; this.b=b; this.through=through; }

    static Head tip(BchElectrum e) throws Exception {
        var row=e.read(BchElectrum.TIP);
        long height=number(row,"height");
        require(height>0,"Invalid DOGE tip");
        return new Head(height,BlockProof.rawHeader(row.get("hex").getAsString()).hash());
    }
    static Head at(BchElectrum e,long height) throws Exception {
        return new Head(height,BlockProof.rawHeader(e.read(ELECTRUM+"header/"+height).get("hex").getAsString()).hash());
    }
    /** The blocks from..to, linked by their own headers. */
    static List<BlockProof.RawHeader> headers(BchElectrum e,long from,long to) throws Exception {
        List<BlockProof.RawHeader> out=new ArrayList<>();
        for (String hex:e.headers(from,to)) {
            var h=BlockProof.rawHeader(hex);
            if (!out.isEmpty() && !h.parent().equals(out.get(out.size()-1).hash())) throw new Conflict();
            out.add(h);
        }
        return out;
    }
    static List<Head> heads(BchElectrum e,long from,long to) throws Exception {
        List<Head> out=new ArrayList<>();
        for (var h:headers(e,from,to)) out.add(new Head(from+out.size(),h.hash()));
        return out;
    }

    static byte[] hash160(String address) {
        require(address.matches("D[1-9A-HJ-NP-Za-km-z]{25,34}"),"Use a DOGE mainnet P2PKH address");
        byte[] hash=KeyTools.addrToHash160(address);
        require(address.equals(KeyTools.hash160ToDogeAddr(hash)),"Invalid DOGE address");
        return hash;
    }
    static String script(String address) { return "76a914"+HexFormat.of().formatHex(hash160(address))+"88ac"; }
    /** The Electrum script hash: SHA-256 of the output script, reversed. */
    static String scriptHash(String address) throws Exception {
        byte[] h=java.security.MessageDigest.getInstance("SHA-256").digest(HexFormat.of().parseHex(script(address)));
        for (int i=0,j=h.length-1;i<j;i++,j--) { byte t=h[i]; h[i]=h[j]; h[j]=t; }
        return HexFormat.of().formatHex(h);
    }
    /** An address's mined transactions after one block and up to another, with their heights. */
    static Map<String,Long> history(BchElectrum e,String address,long after,long through) throws Exception {
        Map<String,Long> out=new TreeMap<>();
        for (JsonElement item:e.read(ELECTRUM+"history/"+scriptHash(address)).getAsJsonArray("history")) {
            var row=item.getAsJsonObject();
            String id=row.get("tx_hash").getAsString();
            long h=number(row,"height");
            require(hex(id),"Invalid DOGE history");
            if (h>0 && h>after && h<=through) require(out.put(id,h)==null,"Repeated DOGE transaction");
        }
        return out;
    }
    /** A transaction's bytes, which hash to its ID. */
    static byte[] bytes(BchElectrum e,String id) throws Exception {
        byte[] raw=HexFormat.of().parseHex(e.read(ELECTRUM+"tx/"+id).get("hex").getAsString());
        require(id.equals(BlockProof.hash(raw)),"DOGE transaction ID and bytes differ");
        return raw;
    }

    @Override public Window read(Head after,Set<String> addresses) throws Exception {
        long count=through-after.height();
        require(!addresses.isEmpty() && count>0 && count<=MAX_BLOCKS,"Invalid DOGE scan range");
        var left=headers(a,after.height()+1,through);
        if (!left.equals(headers(b,after.height()+1,through))) throw new BlockConflict();
        if (!left.get(0).parent().equals(after.hash())) throw new Fork();

        Map<String,Long> found=new HashMap<>();
        Map<String,Set<String>> claims=new HashMap<>();
        Map<String,String> watched=new HashMap<>();
        for (String address:new TreeSet<>(addresses)) {
            watched.put(script(address),address);
            var ids=history(a,address,after.height(),through);
            require(ids.equals(history(b,address,after.height(),through)),"DOGE operators disagree on address history");
            for (var e:ids.entrySet()) {
                Long known=found.put(e.getKey(),e.getValue());
                require(known==null || known.equals(e.getValue()),"DOGE transaction at two heights");
                claims.computeIfAbsent(e.getKey(),k->new HashSet<>()).add(address);
            }
        }
        Map<Long,List<Movement>> moves=new HashMap<>();
        for (var e:found.entrySet())
            moves.computeIfAbsent(e.getValue(),k->new ArrayList<>()).add(movement(e.getKey(),e.getValue(),
                    left.get((int)(e.getValue()-after.height()-1)),watched,claims.get(e.getKey())));

        List<Frame> frames=new ArrayList<>();
        for (int i=0;i<left.size();i++) {
            var h=left.get(i);
            long height=after.height()+1+i;
            frames.add(new Frame(new Head(height,h.hash()),h.parent(),h.time(),moves.getOrDefault(height,List.of())));
        }
        var w=new Window(after,frames.get(frames.size()-1).block(),frames);
        w.verify(after);
        return w;
    }

    private Movement movement(String id,long height,BlockProof.RawHeader block,Map<String,String> watched,Set<String> claimed)
            throws Exception {
        var proof=a.read(ELECTRUM+"merkle/"+id+"/"+height);
        List<String> path=new ArrayList<>();
        for (JsonElement e:proof.getAsJsonArray("merkle")) path.add(e.getAsString());
        long pos=number(proof,"pos");
        require(number(proof,"block_height")==height && block.root().equals(BlockProof.branch(id,pos,path)),
                "DOGE transaction not in the block");
        require(pos>0,"DOGE mining reward needs review");
        byte[] raw=bytes(a,id);
        var tx=RawTx.parse(raw,false);
        List<Leg> debits=new ArrayList<>(),credits=new ArrayList<>();
        Set<String> actual=new HashSet<>(),seen=new HashSet<>();
        long in=0,out=0;
        for (int i=0;i<tx.inputs().size();i++) {
            var point=tx.inputs().get(i);
            require(seen.add(point.id()+":"+point.index()),"Invalid DOGE input");
            // The amount comes from the coin's own bytes: a DOGE signature doesn't cover it.
            var coins=RawTx.parse(bytes(a,point.id()),false).outputs();
            require(point.index()>=0 && point.index()<coins.size(),"Missing DOGE coin");
            var coin=coins.get(point.index());
            in=Math.addExact(in,coin.units());
            String address=watched.get(coin.script());
            if (address!=null) { debits.add(new Leg(i,address,coin.units())); actual.add(address); }
        }
        for (int i=0;i<tx.outputs().size();i++) {
            var o=tx.outputs().get(i);
            out=Math.addExact(out,o.units());
            String address=watched.get(o.script());
            if (address==null) continue;
            actual.add(address);
            if (o.units()>0) credits.add(new Leg(i,address,o.units()));
        }
        require(in>=out,"Insufficient DOGE input value");
        require(actual.equals(claimed),"DOGE history and scripts disagree");
        return new Movement(id,(int)pos,debits,credits,RawTx.print(raw));
    }

    /** Relays through either operator. A transaction a server already holds counts as relayed. */
    static String broadcast(List<BchElectrum> operators,String raw) throws Exception {
        String id=BlockProof.hash(HexFormat.of().parseHex(raw));
        Exception last=null;
        for (var e:operators) {
            try { return e.broadcast(raw); }
            catch (Exception failed) { last=failed; }
            // Sent before and answered too late, or mined since: a server refuses it a second time.
            try { if (raw.equals(HexFormat.of().formatHex(bytes(e,id)))) return id; }
            catch (Exception unknown) { /* it isn't there either */ }
        }
        throw last!=null?last:new IOException("No DOGE server accepted the transaction");
    }
}
