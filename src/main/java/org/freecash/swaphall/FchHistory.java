package org.freecash.swaphall;

import constants.FieldNames;
import constants.IndicesNames;
import core.crypto.KeyTools;
import data.fchData.Block;
import data.fchData.Cash;
import fapi.client.FapiClient;
import java.util.*;
import static org.freecash.swaphall.Model.*;

/** Bounded backfill. Compare the complete block data before projecting the watch list. */
final class FchHistory implements Source {
    private final FapiClient one, two;
    private final long through;
    static final int MAX_BLOCKS=6;
    /** Records in the last read whose block label named another block at the same height. */
    int staleLabels;

    FchHistory(FapiClient one,FapiClient two,long through) {
        distinct(one,two);
        this.one=one;
        this.two=two;
        this.through=through;
    }
    static void distinct(FapiClient one,FapiClient two) {
        require(hex(one.getServiceSid()) && hex(two.getServiceSid())
                && !one.getServiceSid().equals(two.getServiceSid())
                && one.getServicePeerId()!=null && two.getServicePeerId()!=null
                && !one.getServicePeerId().equals(two.getServicePeerId()),"Need two FAPI peers");
    }

    @Override public Window read(Head after,Set<String> addresses) {
        require(!addresses.isEmpty() && through>=after.height() && through-after.height()<=MAX_BLOCKS,
                "Invalid FCH scan range");
        addresses.forEach(FchHistory::validateAddress);
        staleLabels=0;
        Evidence a=read(one,after,addresses);
        Evidence b=read(two,after,addresses);
        staleLabels=Math.max(a.stale,b.stale);
        if (!a.window.tip().equals(b.window.tip())) throw new BlockConflict();
        require(a.equals(b),"FCH history providers disagree");
        return a.window;
    }

    /** One peer's blocks from..to. Each header must hash to its ID and link to the one before. */
    static List<Head> heads(FapiClient client,long from,long to) {
        List<Block> blocks=new FapiSource(()->client,100,null).blocks(client,from,to);
        require(from<=to && blocks.size()==to-from+1,"Missing FCH headers");
        List<Head> heads=new ArrayList<>();
        for (Block b:blocks) {
            require(b.getHeight()==from+heads.size() && b.getId().equals(BlockProof.header(
                    b.getVersion(),b.getPreId(),b.getMerkleRoot(),b.getTime(),b.getBits(),b.getNonce()))
                    && (heads.isEmpty() || heads.get(heads.size()-1).hash().equals(b.getPreId())),"Invalid FCH block");
            heads.add(new Head(b.getHeight(),b.getId()));
        }
        return heads;
    }

    static void validateAddress(String fid) {
        require(fid.matches("F[1-9A-HJ-NP-Za-km-z]{33}")
                && KeyTools.hash160ToFchAddr(KeyTools.addrToHash160(fid)).equals(fid),"Invalid FID");
    }

    // Ignore mutable future spend status on births. Preserve the actual outpoint for each input.
    private record Row(long height,int position,String txid,int index,String outpoint,
                       String owner,long units,String script,boolean spend) {}
    private record Evidence(Window window,List<Row> rows,int stale) {
        // The stale-label count is a diagnostic; the two peers must agree on everything else.
        @Override public boolean equals(Object o) {
            return o instanceof Evidence e && window.equals(e.window) && rows.equals(e.rows);
        }
        @Override public int hashCode() { return Objects.hash(window,rows); }
    }

    private Evidence read(FapiClient client,Head after,Set<String> watches) {
        var source=new FapiSource(()->client,100,null);
        List<Block> headers=source.blocks(client,after.height(),through);
        require(headers.size()==through-after.height()+1,"Missing FCH headers");
        Block anchor=headers.get(0);
        require(anchor.getHeight()==after.height(),"Missing FCH anchor");
        if (!after.hash().equals(anchor.getId())) throw new Fork();
        if (through==after.height()) return new Evidence(new Window(after,after,List.of()),List.of(),0);
        Map<Long,Block> blocks=new LinkedHashMap<>();
        Head previous=after;
        for (Block b:headers.subList(1,headers.size())) {
            require(b.getHeight()==previous.height()+1 && b.getTxCount()>0 && b.getTxCount()<10_000
                    && b.getInValueT()>=0 && b.getOutValueT()>0 && b.getId().equals(BlockProof.header(
                    b.getVersion(),b.getPreId(),b.getMerkleRoot(),b.getTime(),b.getBits(),b.getNonce())),
                    "Invalid FCH block");
            if (!previous.hash().equals(b.getPreId())) throw new Fork();
            previous=new Head(b.getHeight(),b.getId());
            blocks.put(previous.height(),b);
        }

        List<Row> rows=new ArrayList<>();
        int stale=0;
        for (boolean spend:new boolean[]{false,true}) {
            // A chain of coinbase-only blocks has no ordinary inputs by construction.
            if (spend && blocks.values().stream().allMatch(b->b.getTxCount()==1)) continue;
            String field=spend?FieldNames.SPEND_HEIGHT:FieldNames.BIRTH_HEIGHT;
            var cashes=source.search(client,IndicesNames.CASH,field,after.height(),through,Set.of(),Cash.class);
            Set<String> seen=new HashSet<>();
            for (Cash c:cashes) {
                long height=spend?c.getSpendHeight():c.getBirthHeight();
                Block b=blocks.get(height);
                String txid=spend?c.getSpendTxId():c.getBirthTxId();
                int position=spend?c.getSpendTxIndex():c.getBirthTxIndex();
                int index=spend?c.getSpendIndex():c.getBirthIndex();
                String outpoint=c.getBirthTxId()+":"+c.getBirthIndex();
                // The block label is not evidence: each transaction ID and position is proven
                // against the verified header's Merkle root below. After a reorganization the
                // FAPI index can keep the replaced block's label on an otherwise valid record.
                String label=spend?c.getSpendBlockId():c.getBirthBlockId();
                require(b!=null && hex(label),"Inconsistent FCH cash");
                if (!b.getId().equals(label)) stale++;
                require(hex(txid) && hex(c.getBirthTxId()) && c.getBirthIndex()>=0 && seen.add(outpoint)
                        && position>=(spend?1:0) && position<b.getTxCount() && index>=0
                        && c.getValue()>=0 && c.getOwner()!=null,"Inconsistent FCH cash");
                String script=c.getLockScript();
                if (script!=null) script=script.toLowerCase(Locale.ROOT);
                boolean watched=watches.contains(c.getOwner());
                if (script!=null && script.matches("76a914[0-9a-f]{40}88ac")) {
                    require(KeyTools.hash160ToFchAddr(script.substring(6,46)).equals(c.getOwner()),
                            "FCH script and owner differ");
                } else require(!watched,"Unsupported watched FCH script");
                rows.add(new Row(height,position,txid,index,outpoint,c.getOwner(),c.getValue(),script,spend));
            }
        }
        rows.sort(Comparator.comparingLong(Row::height).thenComparingInt(Row::position)
                .thenComparing(Row::spend).thenComparingInt(Row::index));
        List<Frame> frames=new ArrayList<>();
        int cursor=0;
        for (Block b:blocks.values()) {
            long in=0,out=0;
            List<String> ids=new ArrayList<>();
            List<Movement> movements=new ArrayList<>();
            for (int pos=0;pos<b.getTxCount();pos++) {
                List<Leg> inputs=new ArrayList<>(),outputs=new ArrayList<>();
                int ni=0,no=0;
                String id=null;
                while (cursor<rows.size()) {
                    Row r=rows.get(cursor);
                    if (r.height!=b.getHeight() || r.position!=pos) break;
                    require(id==null || id.equals(r.txid),"Conflicting FCH position");
                    id=r.txid;
                    if (r.spend) {
                        require(r.index==ni++,"Missing FCH input");
                        in=Math.addExact(in,r.units);
                    } else {
                        require(r.index==no++,"Missing FCH output");
                        out=Math.addExact(out,r.units);
                    }
                    if (watches.contains(r.owner))
                        (r.spend?inputs:outputs).add(new Leg(r.index,r.owner,r.units));
                    cursor++;
                }
                require(no>0 && (pos==0 || ni>0),"Incomplete FCH transaction");
                ids.add(id);
                if (!inputs.isEmpty() || !outputs.isEmpty()) movements.add(new Movement(id,pos,inputs,outputs));
            }
            require(in==b.getInValueT() && out==b.getOutValueT() && BlockProof.root(ids).equals(b.getMerkleRoot()),
                    "FCH totals or transaction root mismatch");
            frames.add(new Frame(new Head(b.getHeight(),b.getId()),b.getPreId(),b.getTime(),movements));
        }
        require(cursor==rows.size(),"Unused FCH rows");
        Window result=new Window(after,previous,frames);
        result.verify(after);
        return new Evidence(result,rows,stale);
    }
}
