package org.freecash.swaphall;

import com.sun.net.httpserver.HttpServer;
import core.crypto.KeyTools;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CountDownLatch;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.freecash.swaphall.Model.*;
import static org.freecash.swaphall.AuditArchive.*;
import static org.freecash.swaphall.SignedSpend.*;

/**
 * Offline auditor. No ledger, history endpoint, wallet or provider account is used.
 * The optional listener only serves one immutable public result on loopback.
 */
final class EvidenceAudit {
    static class Missing extends RuntimeException { Missing(String message) { super(message); } }
    static class Conflict extends RuntimeException { Conflict(String message) { super(message); } }
    static void need(boolean value,String message) { if (!value) throw new Missing(message); }
    static void check(boolean value,String message) { if (!value) throw new Conflict(message); }

    record Policy(String sid,String owner,String dealerFid,String swapHallId,String swapDealerDid,
                  Network network,String txid,Integer output,Range fch,Range bch) {
        Policy {
            need(hex(sid) && network!=null && hex(txid) && output!=null && output>=0,"Missing order identity");
            FchHistory.validateAddress(dealerFid);
        }
        String id() { return sid+"|"+network+"|"+txid+"|"+output; }
    }
    record Payer(String publicKey,String fch,String bch,int inputs) {}
    record Deposit(At block,long amount,long depth,Payer payer) {}
    record Report(String protocol,String orderId,String hallId,String dealerFid,String owner,
                  boolean tradingEnabled,String status,String stage,String reason,
                  Deposit deposit,ServiceHistory.Terms terms,SettlementAudit.Result settlement,Head fch,Head bch) {}

    static Deposit payer(Policy policy, Chain chain) {
        At at=chain.find(policy.txid);
        need(at.position()>0,"Block reward cannot identify a customer");
        Spend tx=chain.verify(at);
        String expected="76a914"+HexFormat.of().formatHex(KeyTools.addrToHash160(policy.dealerFid))+"88ac";
        check(policy.output<tx.outputs().size(),"Dealer output index out of range");
        Output credit=tx.outputs().get(policy.output);
        check(credit.script().equals(expected) && credit.amount()>0,"Unexpected dealer credit");
        need(tx.outputs().stream().filter(o->expected.equals(o.script())).count()==1,
                "Ambiguous dealer credits");
        String first=fid(tx.first());
        String bch=KeyTools.hash160ToBchBech32Addr(KeyTools.addrToHash160(first));
        return new Deposit(at,credit.amount(),chain.depth(at),new Payer(tx.first(),first,bch,tx.keys().size()));
    }

    static Report review(Policy p,Capture a,Capture b) {
        String stage="PAYER", reason="", status="UNVERIFIED";
        Deposit deposit=null;
        ServiceHistory.Terms terms=null;
        SettlementAudit.Result settlement=null;
        Chain fch=null,bch=null;
        try {
            need(a!=null && b!=null,"Two provider captures required");
            if (p.network==Network.BCH) bch=compare(Network.BCH,p.bch,a.bch(),b.bch());
            else fch=compare(Network.FCH,p.fch,a.fch(),b.fch());
            Chain input=p.network==Network.FCH ? fch : bch;
            deposit=payer(p,input);
            stage="SERVICE";
            if (fch==null) fch=compare(Network.FCH,p.fch,a.fch(),b.fch());
            need(p.owner!=null && hex(p.swapHallId) && hex(p.swapDealerDid),"Missing independent service pins");
            FchHistory.validateAddress(p.owner);
            if (p.network==Network.BCH) {
                long time=fch.positions().get(fch.positions().size()-1).time();
                need(time>=deposit.block.time(),"Freecash coverage ends before payment time");
            }
            ServiceHistory.Terms selected=ServiceHistory.resolve(p,fch,deposit.block);
            check(fid(selected.dealer()).equals(p.dealerFid),"Service and deposit address differ");
            Spend tx=input.verify(deposit.block);
            Set<String> internal=Set.of(selected.dealer(),selected.vault(),selected.recovery());
            need(Collections.disjoint(internal,tx.keys()),"Internal transfer or mixed inputs");
            Set<String> nonDealer=Set.of(script(selected.vault()),script(selected.recovery()));
            need(tx.outputs().stream().noneMatch(o->nonDealer.contains(o.script())),"Multiple watched credits");
            need(tx.outputs().stream().noneMatch(o->o.script().startsWith("6a")),
                    "Customer instructions require separate validation");
            terms=selected;
            stage="SETTLEMENT";
            if (bch==null) bch=compare(Network.BCH,p.bch,a.bch(),b.bch());
            Chain other=p.network==Network.FCH ? bch : fch;
            need(other.positions().get(0).time()<=deposit.block.time()
                    && other.positions().get(other.positions().size()-1).time()>=deposit.block.time(),
                    "Other chain does not bracket payment");
            settlement=SettlementAudit.scan(new SettlementAudit.Order(deposit.block,p.id(),deposit.amount,
                    deposit.payer.publicKey,terms),input,other);
            status=settlement.status();
            stage="COMPLETE_RANGE";
        } catch (Missing gap) {
            reason=gap.getMessage();
        } catch (Conflict conflict) {
            status="DISPUTED";
            reason=conflict.getMessage();
        } catch (RuntimeException unexpected) {
            reason="Unsupported or malformed evidence";
        }
        return new Report("MySwap/audit/1",p.id(),p.swapHallId,p.dealerFid,p.owner,false,status,stage,reason,deposit,terms,settlement,
                fch==null?null:fch.tip(),bch==null?null:bch.tip());
    }

    static void run(String[] args) throws Exception {
        Policy p=read(Path.of(args[1]),Policy.class);
        Report report=review(p,read(Path.of(args[2]),Capture.class),read(Path.of(args[3]),Capture.class));
        String json=JSON.toJson(report);
        System.out.println(json);
        if (args.length==4) return;
        int port=Integer.parseInt(args[4]);
        require(port==8788,"Use the separate debug port 8788");
        HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",port),8);
        String path="/audit/"+digest("MySwap/1|"+p.id()+"|pay");
        byte[] response=json.getBytes(UTF_8);
        server.createContext("/",request->{
            try (request) {
                if (!"GET".equals(request.getRequestMethod())) { request.sendResponseHeaders(405,-1); return; }
                if (!request.getRequestURI().toString().equals(path)) { request.sendResponseHeaders(404,-1); return; }
                request.getResponseHeaders().set("Content-Type","application/json");
                request.getResponseHeaders().set("Cache-Control","no-store");
                request.sendResponseHeaders(200,response.length);
                request.getResponseBody().write(response);
            }
        });
        server.start();
        System.err.println("Read-only evidence report at http://127.0.0.1:8788"+path);
        try { new CountDownLatch(1).await(); }
        finally { server.stop(0); }
    }
}
