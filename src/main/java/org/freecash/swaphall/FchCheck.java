package org.freecash.swaphall;

import constants.FieldNames;
import constants.IndicesNames;
import constants.Values;
import data.apipData.Fcdsl;
import data.fchData.Block;
import data.fchData.Cash;
import fapi.FapiCode;
import fapi.client.FapiClient;
import fapi.message.FapiResponse;
import utils.ObjectUtils;

import java.util.*;

import static org.freecash.swaphall.Model.*;

/** One supervised observation. No scan cursor, order intake or transaction submission. */
final class FchCheck {
    record Credit(String txid, int output, long amount, String blockHash, long height,
                  int position, String address, String script) {}
    record Provider(String host, String serviceId, int queries, long reportedCharge, String emptySearch) {}
    record Result(Head tip, Credit credit, Provider first, Provider second) {}

    private final FapiClient client;
    private final String host;
    private int queries;
    private long charge;

    FchCheck(String host, FapiClient client) {
        this.host = host;
        this.client = client;
        require(client.getAutoRechargeManager()==null,"Recharge enabled");
    }

    static Result live() throws Exception {
        try (ReadSession session = new ReadSession()) {
            String a = "fapi.freecash.org", b = "fapi.cid.cash";
            var one = new FchCheck(a,session.connect("fudp://"+a+":8500"));
            var two = new FchCheck(b,session.connect("fudp://"+b+":8500"));
            return compare(one,two);
        }
    }

    static Result compare(FchCheck a, FchCheck b) {
        require(hex(a.client.getServiceSid()) && hex(b.client.getServiceSid())
                && !a.client.getServiceSid().equals(b.client.getServiceSid())
                && !Objects.equals(a.client.getServicePeerId(),b.client.getServicePeerId()),"Same FAPI service");
        Head tip = a.block(null);
        require(tip.equals(b.block(null)),"FCH tips differ");
        // Select a recent non-coinbase credit on the first index and fetch its exact ID on the other.
        Cash selected = a.cash(null,tip.height());
        require(hex(selected.getId()),"Invalid cash ID");
        Cash other = b.cash(selected.getId(),tip.height());
        Credit credit = credit(selected);
        require(selected.getId().equals(other.getId()) && credit.equals(credit(other)),"FCH output mismatch");
        require(credit.height() <= tip.height(),"FCH tip moved");
        Head block = new Head(credit.height(),credit.blockHash());
        require(block.equals(a.block(credit.height())) && block.equals(b.block(credit.height())),
                "FCH inclusion mismatch");
        return new Result(tip,credit,a.emptyCheck(),b.emptyCheck());
    }

    static Credit credit(Cash c) {
        require(hex(c.getBirthTxId()) && hex(c.getBirthBlockId()) && c.getValue()>0
                && c.getBirthHeight()>0 && c.getBirthTxIndex()>0 && c.getBirthIndex()>=0
                && c.getOwner()!=null && !c.getOwner().isBlank() && c.getLockScript()!=null
                && !c.getLockScript().isBlank(),"Incomplete FCH credit");
        return new Credit(c.getBirthTxId(),c.getBirthIndex(),c.getValue(),c.getBirthBlockId(),
                c.getBirthHeight(),c.getBirthTxIndex(),c.getOwner(),c.getLockScript());
    }

    private FapiResponse query(Fcdsl query) {
        queries++;
        FapiResponse r = client.query("base.search",query);
        require(r != null && r.getCode()!=null,"Missing FAPI reply");
        if (r.getCharged()!=null) charge = Math.addExact(charge,r.getCharged());
        return r;
    }

    private <T> T single(Fcdsl q,Class<T> type) {
        q.addSize(1);
        FapiResponse r = query(q);
        require(r.getCode()==FapiCode.SUCCESS && Long.valueOf(1).equals(r.getGot()),
                host + " FAPI code " + r.getCode());
        List<T> list = ObjectUtils.objectToList(r.getData(),type);
        require(list != null && list.size()==1 && list.get(0)!=null,"Missing FAPI row");
        return list.get(0);
    }
    Head block(Long height) {
        Fcdsl q = new Fcdsl();
        q.setEntity(IndicesNames.BLOCK);
        if (height!=null) q.addNewQuery().addNewRange().addNewFields(FieldNames.HEIGHT)
                .addGte(height.toString()).addLte(height.toString());
        q.addSort(FieldNames.HEIGHT,Values.DESC);
        Block block = single(q,Block.class);
        return new Head(block.getHeight(),block.getId());
    }

    private Cash cash(String id,long height) {
        Fcdsl q = new Fcdsl();
        q.setEntity(IndicesNames.CASH);
        if (id == null) {
            q.addNewQuery().addNewRange().addNewFields(FieldNames.BIRTH_HEIGHT)
                    .addGte(Long.toString(Math.max(0,height-120))).addLte(Long.toString(height));
            q.getQuery().addNewTerms().addNewFields(FieldNames.BIRTH_TX_INDEX).addNewValues("1");
            q.addSort(FieldNames.BIRTH_HEIGHT,Values.DESC);
            q.addSort(FieldNames.ID,Values.ASC);
        } else q.addNewQuery().addNewTerms().addNewFields(FieldNames.ID).addNewValues(id);
        return single(q,Cash.class);
    }

    private Provider emptyCheck() {
        Fcdsl q = new Fcdsl();
        q.setEntity(IndicesNames.BLOCK);
        q.addNewQuery().addNewRange().addNewFields(FieldNames.HEIGHT).addLt("0");
        q.addSize(1);
        FapiResponse r = query(q);
        require(r.getCode() == FapiCode.NOT_FOUND,"Unexpected empty search code "+r.getCode());
        String status = FapiSource.countedEmpty(r) ? "COUNTED_EMPTY" : "UNVERIFIED_NOT_FOUND";
        return new Provider(host,client.getServiceSid(),queries,charge,status);
    }
}
