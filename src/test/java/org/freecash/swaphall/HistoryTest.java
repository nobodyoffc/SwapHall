package org.freecash.swaphall;

import com.google.gson.*;
import core.crypto.KeyTools;
import data.apipData.Fcdsl;
import data.fchData.Block;
import data.fchData.Cash;
import fapi.client.FapiClient;
import fapi.message.FapiResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

import static org.freecash.swaphall.Model.*;
import static org.freecash.swaphall.BchCheck.*;
import static org.junit.jupiter.api.Assertions.*;

class HistoryTest {
    @TempDir Path dir;
    static final String pkh="12".repeat(20), script="76a914"+pkh+"88ac";
    /** A serialized transaction: version 1, inputs (txid, index), outputs (units, script), locktime 0. */
    static String rawTx(List<String[]> inputs,List<Object[]> outputs) {
        var b=new StringBuilder("01000000").append(String.format("%02x",inputs.size()));
        for (String[] in:inputs) {
            byte[] id=HexFormat.of().parseHex(in[0]);
            for (int i=id.length-1;i>=0;i--) b.append(String.format("%02x",id[i]));
            b.append(String.format("%02x000000",Integer.parseInt(in[1]))).append("00ffffffff");
        }
        b.append(String.format("%02x",outputs.size()));
        for (Object[] out:outputs) {
            long v=(Long)out[0];
            for (int i=0;i<8;i++) b.append(String.format("%02x",(v>>>(8*i))&0xff));
            String sc=(String)out[1];
            b.append(String.format("%02x",sc.length()/2)).append(sc);
        }
        return b.append("00000000").toString();
    }
    // Real serialized transactions, so that the IDs are their double-SHA256 as a node or an
    // Electrum server reports them. The parent pays 11 units to the watched script at output 1.
    static final String parentHex=rawTx(List.<String[]>of(new String[]{digest("grandparent"),"0"}),
            List.<Object[]>of(new Object[]{5L,"51"},new Object[]{11L,script}));
    static final String parent=BlockProof.hash(HexFormat.of().parseHex(parentHex));
    static final String txHex=rawTx(List.<String[]>of(new String[]{parent,"1"}),List.<Object[]>of(new Object[]{10L,script})),
            coinHex=HexFormat.of().formatHex("reward".getBytes());
    static final String tx=BlockProof.hash(HexFormat.of().parseHex(txHex)),
            coin=BlockProof.hash(HexFormat.of().parseHex(coinHex));
    static final Head anchor=new Head(40,digest("anchor"));
    static final String version="20000000",root=BlockProof.root(List.of(coin,tx));
    static final String hash=BlockProof.header(version,anchor.hash(),root,101,1,2);
    static final String headerHex=HexFormat.of().formatHex(BlockProof.headerBytes(version,anchor.hash(),root,101,1,2));
    static final String fid=KeyTools.hash160ToFchAddr(pkh);
    static final String bch=KeyTools.hash160ToBchBech32Addr(HexFormat.of().parseHex(pkh));

    static Cash credit(String id,int pos,int output,long value) {
        Cash c=new Cash();
        c.setBirthHeight(41L); c.setBirthTxId(id); c.setBirthBlockId(hash); c.setBirthTxIndex(pos);
        c.setBirthIndex(output); c.setValue(value); c.setOwner(fid); c.setLockScript(script);
        return c;
    }
    static class Peer extends FapiClient {
        final Block anchorBlock=new Block(), block=new Block();
        final Cash reward=credit(coin,0,0,20), payment=credit(tx,1,0,10), debit=credit(parent,1,2,11);
        boolean missingSpend;
        int calls;
        Peer(String name) {
            super(null,name,digest(name));
            anchorBlock.setHeight(40L); anchorBlock.setId(anchor.hash());
            block.setId(hash); block.setHeight(41L); block.setTime(101L); block.setPreId(anchor.hash());
            block.setBits(1L); block.setVersion(version); block.setNonce(2L); block.setMerkleRoot(root);
            block.setTxCount(2); block.setInValueT(11L); block.setOutValueT(30L);
            debit.setBirthHeight(32L); debit.setBirthBlockId(digest("older"));
            debit.setSpendHeight(41L); debit.setSpendTxId(tx); debit.setSpendBlockId(hash);
            debit.setSpendTxIndex(1); debit.setSpendIndex(0);
        }
        @Override public FapiResponse query(String api,Fcdsl q) {
            calls++;
            assertEquals("base.search",api);
            assertNull(q.getQuery().getTerms());
            assertNull(q.getFilter());
            var range=q.getQuery().getRange();
            List<?> rows=switch (range.getFields()[0]) {
                case "height" -> range.getLte().equals("40")?List.of(anchorBlock):List.of(anchorBlock,block);
                case "birthHeight" -> List.of(payment,reward);
                case "spendHeight" -> missingSpend?List.of():List.of(debit);
                default -> throw new AssertionError();
            };
            return FapiResponse.success("r",rows,(long)rows.size(),(long)rows.size(),null);
        }
    }

    @Test void fchChecksEveryInputAndOutputEvenForQuietWatches() {
        Peer a=new Peer("a"), b=new Peer("b");
        var source=new FchHistory(a,b,41);
        var frame=source.read(anchor,Set.of(fid)).frames().get(0);
        assertEquals(2,frame.transactions().size());
        assertEquals(11,frame.transactions().get(1).inputs().get(0).amount());
        assertEquals(10,frame.transactions().get(1).outputs().get(0).amount());
        assertEquals(3,a.calls); assertEquals(3,b.calls);
        Set<String> quiet=Set.of(KeyTools.hash160ToFchAddr("34".repeat(20)));
        assertTrue(source.read(anchor,quiet).frames().get(0).transactions().isEmpty());
        b.debit.setBirthTxId(digest("different"));
        assertThrows(IllegalArgumentException.class,()->source.read(anchor,quiet));
        b.debit.setBirthTxId(parent);
        b.missingSpend=true;
        assertThrows(IllegalArgumentException.class,()->source.read(anchor,Set.of(fid)));
        assertThrows(IllegalArgumentException.class,()->new FchHistory(a,a,41));
    }

    // Seen on both FAPI servers at FCH 3578009: after a reorganization, two outputs kept the
    // replaced block's ID. The Merkle root and totals still prove the transactions.
    @Test void aStaleBlockLabelIsCountedButMerkleAndTotalsStillDecide() {
        Peer a=new Peer("a"), b=new Peer("b");
        var source=new FchHistory(a,b,41);
        a.payment.setBirthBlockId(digest("replaced"));
        b.payment.setBirthBlockId(digest("replaced"));
        assertEquals(10,source.read(anchor,Set.of(fid)).frames().get(0).transactions().get(1).outputs().get(0).amount());
        assertEquals(1,source.staleLabels);
        // Only one peer's label is stale: still the same evidence.
        b.payment.setBirthBlockId(hash);
        source.read(anchor,Set.of(fid));
        assertEquals(1,source.staleLabels);
        // A stale label does not excuse a transaction outside the proven list.
        a.payment.setBirthTxId(digest("elsewhere"));
        b.payment.setBirthTxId(digest("elsewhere"));
        assertThrows(IllegalArgumentException.class,()->source.read(anchor,Set.of(fid)));
        a.payment.setBirthTxId(tx); b.payment.setBirthTxId(tx);
        a.payment.setBirthBlockId("not hex"); b.payment.setBirthBlockId("not hex");
        assertThrows(IllegalArgumentException.class,()->source.read(anchor,Set.of(fid)));
        a.payment.setBirthBlockId(hash); b.payment.setBirthBlockId(hash);
        assertEquals(0,new FchHistory(a,b,41).staleLabels);
        source.read(anchor,Set.of(fid));
        assertEquals(0,source.staleLabels);
    }

    @Test void invalidHeaderWrongTotalsAndScriptSubstitutionStopScan() {
        Peer a=new Peer("a"), b=new Peer("b");
        var source=new FchHistory(a,b,41);
        a.block.setNonce(3L);
        assertThrows(IllegalArgumentException.class,()->source.read(anchor,Set.of(fid)));
        a.block.setNonce(2L);
        a.block.setOutValueT(31L);
        assertThrows(IllegalArgumentException.class,()->source.read(anchor,Set.of(fid)));
        a.block.setOutValueT(30L);
        a.payment.setOwner(KeyTools.hash160ToFchAddr("34".repeat(20)));
        assertThrows(IllegalArgumentException.class,()->source.read(anchor,Set.of(fid)));
        a.anchorBlock.setId(digest("fork"));
        assertThrows(Fork.class,()->source.read(anchor,Set.of(fid)));
    }

    private static JsonObject json(String pattern,Object... args) {
        return JsonParser.parseString(pattern.formatted(args)).getAsJsonObject();
    }

    static class BchReplies implements Get {
        final JsonObject index=json("""
          {"page":1,"totalPages":1,"hash":"%s","height":41,"time":101,"version":536870912,
           "nonce":"2","bits":"00000001","previousBlockHash":"%s","merkleRoot":"%s","txCount":2,
           "confirmations":2,"txs":[
            {"txid":"%s","blockHash":"%s","blockHeight":41,"vin":[{"isAddress":false}],"vout":[{"isAddress":false}]},
            {"txid":"%s","blockHash":"%s","blockHeight":41,
             "vin":[{"isAddress":true,"addresses":["bitcoincash:%s"]}],
             "vout":[{"isAddress":true,"addresses":["bitcoincash:%s"]}]}]}
          """,hash,anchor.hash(),root,coin,hash,tx,hash,bch,bch);
        final JsonObject bookTx=json("""
          {"txid":"%s","blockHash":"%s","blockHeight":41,"confirmations":2,"valueIn":"11","value":"10",
           "vin":[{"txid":"%s","n":0,"vout":1,"value":"11"}],"vout":[{"n":0,"hex":"%s","value":"10"}]}
          """,tx,hash,parent,script);
        final JsonObject bookPrev=json("""
          {"txid":"%s","confirmations":5,"vout":[{},{"n":1,"hex":"%s","value":"11"}]}
          """,parent,script);
        final JsonObject block=json("""
          {"hash":"%s","height":41,"time":101,"versionHex":"20000000","nonce":2,"bits":"00000001",
           "previousblockhash":"%s","merkleroot":"%s","tx":["%s","%s"],"nTx":2,"isMainChain":true,"confirmations":2}
          """,hash,anchor.hash(),root,coin,tx);
        final JsonObject history=json("""
          {"pagesTotal":0,"currentPage":0,"cashAddress":"bitcoincash:%s","txs":[[
            {"txid":"%s","blockheight":41,"blockhash":"%s","confirmations":1,
             "vin":[{"txid":"%s","vout":1}],
             "vout":[{"value":0.00000010,"n":0,"scriptPubKey":{"hex":"%s"}}]},200],
             [{"txid":"%s"},200]]}
          """,bch,tx,hash,parent,script,digest("mempool"));
        final JsonObject prev=json("""
          {"txid":"%s","confirmations":10,"vout":[{},{"n":1,"value":0.00000011,"scriptPubKey":{"hex":"%s"}}]}
          """,parent,script);
        final JsonObject chair=json("""
          {"transaction":{"hash":"%s","block_id":41,"is_coinbase":false,"input_count":1,"input_total":11,
             "output_count":1,"output_total":10},
           "inputs":[{"transaction_hash":"%s","index":1,"spending_index":0,"value":11,"script_hex":"%s"}],
           "outputs":[{"transaction_hash":"%s","index":0,"block_id":41,"value":10,"script_hex":"%s"}]}
          """,tx,parent,script,tx,script);
        final JsonObject address=json("""
          {"address":{"transaction_count":1},"transactions":["%s"]}
          """,tx);
        // The hall's own node: getblock verbosity 3, every input with the coin it spends.
        final JsonObject node=json("""
          {"hash":"%s","height":41,"time":101,"versionHex":"20000000","nonce":2,"bits":"00000001",
           "previousblockhash":"%s","merkleroot":"%s","nTx":2,"confirmations":2,"tx":[
            {"txid":"%s","hex":"%s","vin":[{"coinbase":"00"}],"vout":[{"value":0.00000020,"n":0,"scriptPubKey":{"hex":"51"}}]},
            {"txid":"%s","hex":"%s","vin":[{"txid":"%s","vout":1,"prevout":{"value":0.00000011,"scriptPubKey":{"hex":"%s"}}}],
             "vout":[{"value":0.00000010,"n":0,"scriptPubKey":{"hex":"%s"}}]}]}
          """,hash,anchor.hash(),root,coin,coinHex,tx,txHex,parent,script,script);
        // Electrum: a confirmed entry and a pending one; the payment is at position 1 under the coinbase.
        final JsonObject electrumHistory=json("""
          {"history":[{"tx_hash":"%s","height":41},{"tx_hash":"%s","height":0}]}
          """,tx,digest("mempool"));
        final JsonObject electrumProof=json("""
          {"block_height":41,"pos":1,"merkle":["%s"]}
          """,coin);
        int requests,backup;
        String offline="none";
        @Override public JsonObject read(String url) throws Exception {
            requests++;
            if (url.startsWith(offline)) throw new BchProviders.Unavailable("Simulated outage");
            if (url.startsWith(CHAIR)) backup++;
            if (url.equals(BOOK)) return json("""
              {"backend":{"chain":"main","bestBlockHash":"%s","blocks":41},
               "blockbook":{"coin":"Bcash","inSync":true,"bestHeight":41}}
              """,hash);
            if (url.equals(BOOK+"block/41")) return index;
            if (url.equals(BchNode.TIP))
                return json("{'chain':'main','bestblockhash':'%s','initialblockdownload':false,'blocks':41}",hash);
            if (url.equals(NODE+"block/41")) return node;
            if (url.equals(NODE+"hash/41")) return json("{'height':41,'hash':'%s'}",hash);
            if (url.equals(BchElectrum.TIP) || url.equals(ELECTRUM+"header/41"))
                return json("{'height':41,'hex':'%s'}",headerHex);
            if (url.equals(ELECTRUM+"history/"+BchHistory.scriptHash(bch))) return electrumHistory;
            if (url.equals(ELECTRUM+"tx/"+tx)) return json("{'hex':'%s'}",txHex);
            if (url.equals(ELECTRUM+"tx/"+parent)) return json("{'hex':'%s'}",parentHex);
            if (url.equals(ELECTRUM+"merkle/"+tx+"/41")) return electrumProof;
            if (url.equals(BOOK+"tx/"+tx)) return bookTx;
            if (url.equals(BOOK+"tx/"+parent)) return bookPrev;
            if (url.equals(ACTOR+"blockchain/getBlockchainInfo"))
                return json("{'chain':'main','bestblockhash':'%s','initialblockdownload':false,'blocks':41}",hash);
            if (url.equals(ACTOR+"rawtransactions/getRawTransaction/"+tx+"?verbose=true"))
                return history.getAsJsonArray("txs").get(0).getAsJsonArray().get(0).getAsJsonObject();
            if (url.equals(CHAIR+"stats"))
                return json("{'context':{'code':200},'data':{'best_block_height':41,'best_block_hash':'%s'}}",hash);
            if (url.equals(ACTOR+"block/detailsByHeight/41")) return block;
            if (url.equals(ACTOR+"address/transactions/bitcoincash:"+bch)) return history;
            if (url.equals(ACTOR+"rawtransactions/getRawTransaction/"+parent+"?verbose=true")) return prev;
            var response=json("""
              {"context":{"code":200,"state":42},"data":{}}
              """);
            var data=response.getAsJsonObject("data");
            if (url.equals(CHAIR+"dashboards/block/41"))
                data.add("41",json("{'block':{'hash':'%s','id':41,'transaction_count':2}}",hash));
            else if (url.equals(CHAIR+"dashboards/address/"+bch+"?limit=100")) data.add(bch,address);
            else if (url.equals(CHAIR+"dashboards/transactions/"+tx)) data.add(tx,chair);
            else throw new AssertionError(url);
            return response;
        }
    }
    @Test void bchUsesExactPrevoutsAndSkipsPendingTransactions() throws Exception {
        var replies=new BchReplies();
        var w=new BchHistory(replies,41).read(anchor,Set.of(bch));
        var txs=w.frames().get(0).transactions();
        assertEquals(List.of(new Movement(tx,1,List.of(new Leg(0,bch,11)),List.of(new Leg(0,bch,10)))),txs);
        assertEquals(6,replies.requests);
        assertEquals(0,replies.backup);
        replies.prev.getAsJsonArray("vout").get(1).getAsJsonObject().addProperty("value",0.00000012);
        assertThrows(IllegalArgumentException.class,()->new BchHistory(replies,41).read(anchor,Set.of(bch)));
    }

    @Test void replacedBlocksAreNamedByBothSourcesOrNotAtAll() throws Exception {
        Head block=new Head(41,hash);
        var replies=new BchReplies();
        for (String first:List.of(BOOK,NODE,ELECTRUM))
            assertEquals(List.of(block),MonitorSources.bchHeads(first,replies,replies,41,41));
        assertEquals(0,replies.backup);
        // No stand-in: with one source down the reorganization waits.
        for (String lost:List.of(BOOK,ACTOR)) {
            replies.offline=lost;
            assertThrows(IllegalArgumentException.class,()->MonitorSources.bchHeads(BOOK,replies,replies,41,41));
        }
        var peer=new Peer("one") {
            @Override public FapiResponse query(String api,Fcdsl q) {
                return FapiResponse.success("r",List.of(this.block),1L,1L,null);
            }
        };
        assertEquals(List.of(block),FchHistory.heads(peer,41,41));
        assertThrows(IllegalArgumentException.class,()->FchHistory.heads(peer,40,41));
        peer.block.setNonce(3L);
        assertThrows(IllegalArgumentException.class,()->FchHistory.heads(peer,41,41));
        assertThrows(MonitorSources.Conflict.class,()->MonitorSources.agreed(List.of(block),List.of(anchor)));
    }

    @Test void ownNodeAndActorForthAgreeWithoutBlockchair() throws Exception {
        var expected=new BchHistory(new BchReplies(),41).read(anchor,Set.of(bch));
        var replies=new BchReplies();
        List<List<String>> names=new ArrayList<>();
        BchProviders.Read<Window> read=p->{
            var w=new BchHistory(replies,41).readPair(p,anchor,Set.of(bch));
            names.add(p.names());
            return w;
        };
        assertEquals(expected,BchProviders.verified(NODE,replies,read));
        assertEquals(List.of("BCHN node","ActorForth"),names.get(0));
        assertEquals(0,replies.backup);
        // The node is not asked for any address: one block read covers the watch list.
        // A block outside the prune window: Blockchair stands in for the node for this round.
        replies.offline=NODE;
        names.clear();
        assertEquals(expected,BchProviders.verified(NODE,replies,read));
        assertEquals(List.of("Blockchair","ActorForth"),names.get(0));
        assertTrue(replies.backup>0);
    }

    @Test void electrumAndActorForthAgreeWithoutBlockchair() throws Exception {
        var expected=new BchHistory(new BchReplies(),41).read(anchor,Set.of(bch));
        var replies=new BchReplies();
        List<List<String>> names=new ArrayList<>();
        BchProviders.Read<Window> read=p->{
            var w=new BchHistory(replies,41).readPair(p,anchor,Set.of(bch));
            names.add(p.names());
            return w;
        };
        assertEquals(expected,BchProviders.verified(ELECTRUM,replies,read));
        assertEquals(List.of("Electrum","ActorForth"),names.get(0));
        assertEquals(0,replies.backup);
        replies.offline=ELECTRUM;
        names.clear();
        assertEquals(expected,BchProviders.verified(ELECTRUM,replies,read));
        assertEquals(List.of("Blockchair","ActorForth"),names.get(0));
    }

    @Test void electrumEvidenceIsCheckedByHashing() {
        for (int c=0;c<6;c++) {
            var replies=new BchReplies() {
                int variant;
                @Override public JsonObject read(String url) throws Exception {
                    var r=super.read(url);
                    if (variant==1 && url.equals(ELECTRUM+"tx/"+tx)) return json("{'hex':'%s'}",parentHex);
                    if (variant==2 && url.equals(ELECTRUM+"tx/"+parent)) return json("{'hex':'%s'}",txHex);
                    if (variant==3 && url.equals(ELECTRUM+"header/41"))
                        return json("{'height':41,'hex':'%s'}",HexFormat.of().formatHex(
                                BlockProof.headerBytes(version,anchor.hash(),root,101,1,3)));
                    return r;
                }
            };
            replies.variant=c;
            switch (c) {
                case 0 -> replies.electrumProof.addProperty("pos",0);
                case 4 -> replies.electrumHistory.getAsJsonArray("history").remove(0);
                case 5 -> replies.electrumHistory.getAsJsonArray("history").get(0).getAsJsonObject().addProperty("height",40);
                default -> {}
            }
            BchProviders.Read<Window> read=p->new BchHistory(replies,41).readPair(p,anchor,Set.of(bch));
            assertThrows(IllegalArgumentException.class,()->BchProviders.verified(ELECTRUM,replies,read),"case "+c);
            assertEquals(0,replies.backup,"case "+c);
        }
    }

    @Test void rawTransactionsAndBranchesParse() {
        var parsed=BchRawTx.parse(HexFormat.of().parseHex(txHex));
        assertEquals(List.of(new BchRawTx.Outpoint(parent,1)),parsed.inputs());
        assertEquals(List.of(new BchTransfer.Output(10,script)),parsed.outputs());
        assertThrows(IllegalArgumentException.class,()->BchRawTx.parse(HexFormat.of().parseHex(txHex+"00")));
        assertThrows(IllegalArgumentException.class,()->BchRawTx.parse(HexFormat.of().parseHex(txHex.substring(0,40))));
        // A CashTokens output: prefix, category, bitfield 0x10 (amount only), amount 1000, then P2PKH.
        String token="ef"+"cd".repeat(32)+"10"+"fde803";
        var withToken=BchRawTx.parse(HexFormat.of().parseHex(rawTx(List.<String[]>of(new String[]{parent,"1"}),
                List.<Object[]>of(new Object[]{800L,token+script}))));
        assertEquals(List.of(new BchTransfer.Output(800,script)),withToken.outputs());
        // An NFT with a 2-byte commitment and no amount.
        assertArrayEquals(HexFormat.of().parseHex(script),BchRawTx.lockingScript(
                HexFormat.of().parseHex("ef"+"cd".repeat(32)+"60"+"02abcd"+script)));
        for (String bad:List.of("ef"+"cd".repeat(32)+"00","ef"+"cd".repeat(32)+"80","ef"+"cd".repeat(32)+"40"+"01ab",
                "ef"+"cd".repeat(32)+"1000","ef"+"cd".repeat(31)))
            assertThrows(IllegalArgumentException.class,()->BchRawTx.lockingScript(HexFormat.of().parseHex(bad+script)),bad);
        assertEquals(root,BlockProof.branch(tx,1,List.of(coin)));
        assertEquals(root,BlockProof.branch(coin,0,List.of(tx)));
        assertNotEquals(root,BlockProof.branch(tx,0,List.of(coin)));
        assertThrows(IllegalArgumentException.class,()->BlockProof.branch(tx,2,List.of(coin)));
        var header=BlockProof.rawHeader(headerHex);
        assertEquals(hash,header.hash());
        assertEquals(anchor.hash(),header.parent());
        assertEquals(root,header.root());
        assertEquals(101,header.time());
    }

    @Test void nodeEvidenceIsCheckedAndNeverReplacedWhenItDisagrees() {
        BchProviders.Read<Window> read;
        for (int c=0;c<5;c++) {
            var replies=new BchReplies();
            var payment=replies.node.getAsJsonArray("tx").get(1).getAsJsonObject();
            switch (c) {
                case 0 -> payment.getAsJsonArray("vin").get(0).getAsJsonObject().getAsJsonObject("prevout")
                        .addProperty("value",0.00000012);
                case 1 -> payment.addProperty("hex","00");
                case 2 -> replies.node.addProperty("confirmations",-1);
                case 3 -> payment.getAsJsonArray("vin").get(0).getAsJsonObject().remove("prevout");
                default -> payment.getAsJsonArray("vout").get(0).getAsJsonObject().getAsJsonObject("scriptPubKey")
                        .addProperty("hex","76a914"+"56".repeat(20)+"88ac");
            }
            read=p->new BchHistory(replies,41).readPair(p,anchor,Set.of(bch));
            final var r=read;
            assertThrows(IllegalArgumentException.class,()->BchProviders.verified(NODE,replies,r),"case "+c);
            assertEquals(0,replies.backup,"case "+c);
        }
    }

    @Test void bchRejectsIncompletePagesMissingPaymentAndReorderedBlock() {
        var replies=new BchReplies();
        var source=new BchHistory(replies,41);
        replies.history.addProperty("pagesTotal",1);
        assertThrows(IllegalArgumentException.class,()->source.read(anchor,Set.of(bch)));
        replies.history.addProperty("pagesTotal",0);
        replies.offline=BOOK;
        replies.address.getAsJsonObject("address").addProperty("transaction_count",2);
        assertThrows(IllegalArgumentException.class,()->source.read(anchor,Set.of(bch)));
        replies.address.getAsJsonObject("address").addProperty("transaction_count",1);
        replies.address.getAsJsonArray("transactions").set(0,new JsonPrimitive(digest("other")));
        assertThrows(IllegalArgumentException.class,()->source.read(anchor,Set.of(bch)));
        replies.block.getAsJsonArray("tx").set(0,new JsonPrimitive(digest("wrong")));
        assertThrows(IllegalArgumentException.class,()->BchHistory.header(replies.block,41));
    }

    @Test void replaceOnlyTheUnavailableProviderAndRestartVerificationOfTheWholeRange() throws Exception {
        var expected=new BchHistory(new BchReplies(),41).read(anchor,Set.of(bch));
        for (String lost:List.of(BOOK,ACTOR,BOOK+"tx/"+parent,ACTOR+"rawtransactions/")) {
            var replies=new BchReplies();
            replies.offline=lost;
            var reader=new BchHistory(replies,41);
            assertEquals(expected,reader.read(anchor,Set.of(bch)));
            assertEquals(3,replies.backup);
            assertEquals(lost.startsWith(BOOK)?List.of("Blockchair","ActorForth"):
                    List.of("BCHBlockExplorer","Blockchair"),reader.providers());
        }
    }

    @Test void disagreementAndMalformedResponsesAreNeverReplaced() {
        var replies=new BchReplies();
        replies.bookTx.getAsJsonArray("vout").get(0).getAsJsonObject().addProperty("hex","00");
        assertThrows(IllegalArgumentException.class,()->new BchHistory(replies,41).read(anchor,Set.of(bch)));
        replies.index.addProperty("txCount",3);
        assertThrows(IllegalArgumentException.class,()->new BchHistory(replies,41).read(anchor,Set.of(bch)));
        assertEquals(0,replies.backup);
        assertThrows(IOException.class,()->new BchHistory(url->{throw new BchProviders.Unavailable("down");},41)
                .read(anchor,Set.of(bch)));
    }

    @Test void quotaPauseCostsNoFapiAndRetryCommitsOnlyOnce() throws Exception {
        Path file=dir.resolve("observations.db");
        Config config=LedgerTest.config();
        String sid=config.dealers().get(0).sid();
        try (var db=new Ledger(file,config,true)) {
            Source unexpected=(a,w)->{throw new AssertionError("FAPI billed during quota failure");};
            Source quota=(a,w)->{throw new IOException("HTTP 430");};
            var before=db.listings();
            var status=new HallScanner(db,unexpected,quota).scan(true);
            assertEquals(Coverage.INCOMPLETE,status.coverage());
            assertEquals(config.start(),status.tips());
            assertEquals(before,db.listings());
            assertThrows(IllegalStateException.class,()->db.page(sid,0,100,true));
        }
        assertThrows(IllegalArgumentException.class,()->new Ledger(file,config));
        for (int i=0;i<2;i++) {
            try (var db=new Ledger(file,config,true)) {
                var status=new HallScanner(db,LedgerTest.fch(config),LedgerTest.bch(config)).scan(true);
                assertEquals(Coverage.COMPLETE,status.coverage());
                assertEquals(2,db.page(sid,0,100,true).entries().size());
                assertFalse(status.tradingEnabled());
            }
        }
    }

    @Test void enforceBothBudgetsAndRejectInvalidAddressesBeforeNetwork() {
        var a=new Peer("a"); var b=new Peer("b");
        assertThrows(IllegalArgumentException.class,()->new FchHistory(a,b,47).read(anchor,Set.of(fid)));
        assertThrows(IllegalArgumentException.class,()->new FchHistory(a,b,41).read(anchor,Set.of("bad")));
        var replies=new BchReplies();
        assertThrows(IllegalArgumentException.class,()->new BchHistory(replies,44).read(anchor,Set.of(bch)));
        assertThrows(IllegalArgumentException.class,()->new BchHistory(replies,41).read(anchor,Set.of("bad")));
        assertEquals(0,replies.requests);
        assertEquals(0,a.calls+b.calls);
    }

    @Test void bothHistorySourcesMustAgreeBeforePublishingPayment() throws Exception {
        String owner="owner", hall=digest("hall"), sid=digest("dealer");
        byte[] v=HexFormat.of().parseHex("34".repeat(20)), r=HexFormat.of().parseHex("56".repeat(20));
        var f=new Side(fid,KeyTools.hash160ToFchAddr(v),KeyTools.hash160ToFchAddr(r),0,0,0,1, 1, 546,2000);
        var b=new Side(bch,KeyTools.hash160ToBchBech32Addr(v),KeyTools.hash160ToBchBech32Addr(r),11,0,0,1, 1, 546,2000);
        var d=new Dealer(sid,owner,hall,digest("revision"),20,5,f,b);
        assertTrue(RegistrationCheck.pairedAddresses(d));
        Config c=new Config(hall,List.of(owner),new Tips(anchor,anchor),List.of(d));
        Peer first=new Peer("a"), second=new Peer("b");
        for (Peer p:List.of(first,second)) {
            p.debit.setOwner(KeyTools.hash160ToFchAddr("78".repeat(20)));
            p.debit.setLockScript("76a914"+"78".repeat(20)+"88ac");
        }
        var replies=new BchReplies();
        Get transport=url->{
            for (String quiet:List.of(b.vault(),b.recovery())) {
                if (url.equals(CHAIR+"dashboards/address/"+quiet+"?limit=100"))
                    return json("""
                        {"context":{"code":200,"state":42},"data":{"%s":{"address":{"transaction_count":0},"transactions":[]}}}
                        """,quiet);
                if (url.equals(ACTOR+"address/transactions/bitcoincash:"+quiet))
                    return json("""
                        {"pagesTotal":0,"currentPage":0,"cashAddress":"bitcoincash:%s","txs":[]}
                        """,quiet);
            }
            return replies.read(url);
        };
        try (Ledger db=new Ledger(dir.resolve("pair.db"),c,true)) {
            var scanner=new HallScanner(db,new FchHistory(first,second,41),new BchHistory(transport,41));
            second.missingSpend=true;
            assertEquals(Coverage.INCOMPLETE,scanner.scan(true).coverage());
            assertEquals(c.start(),db.status().tips());
            assertEquals(11,db.listings().get(0).bch().dealer());
            assertTrue(db.payments(Network.BCH,tx).isEmpty());
            second.missingSpend=false;
            assertEquals(Coverage.COMPLETE,scanner.scan(true).coverage());
            assertEquals(30,db.listings().get(0).fch().dealer());
            assertEquals(10,db.listings().get(0).bch().dealer());
            assertEquals(Kind.REVIEW,db.payments(Network.FCH,coin).get(0).event().kind());
            assertEquals(Kind.INTERNAL,db.payments(Network.BCH,tx).get(0).event().kind());
            var orders=db.page(sid,0,100,true);
            assertEquals(1,orders.entries().size());
            assertEquals(Network.FCH,orders.entries().get(0).event().network());
            assertEquals(tx,orders.entries().get(0).event().txid());
        }
    }
}
