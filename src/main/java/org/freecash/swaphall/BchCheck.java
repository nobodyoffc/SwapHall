package org.freecash.swaphall;

import com.google.gson.*;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import static org.freecash.swaphall.Model.*;

/** Read one public BCH block and compare the same transaction across the two indexes. */
final class BchCheck {
    static final String BOOK = "https://bchblockexplorer.com/api/v2/";
    static final String CHAIR = "https://api.blockchair.com/bitcoin-cash/";
    static final String ACTOR = "https://rest.bch.actorforth.org/v2/";
    /** The hall's own node; see {@link BchNode}. Not a network URL. */
    static final String NODE = "bchn:";
    /** Public Electrum servers; see {@link BchElectrum}. Not a network URL. */
    static final String ELECTRUM = "electrum:";
    private static final int MAX_BYTES = 4*1024*1024;
    interface Get { JsonObject read(String url) throws Exception; }
    record Result(Head tip, Head block, String txid, int outputs, long totalUnits, int httpRequests,
                  List<String> providers,Map<String,Integer> requestCounts) {}

    static Result live() throws Exception {
        return compare(new Http(5,5,5));
    }

    static final class Http implements Get {
        private static final ScheduledExecutorService BODIES=Executors.newSingleThreadScheduledExecutor(r->{
            Thread t=new Thread(r,"bch-read-deadline");
            t.setDaemon(true);
            return t;
        });
        private final int bookLimit, chairLimit, actorLimit;
        int bookRequests, chairRequests, actorRequests;
        String unavailableHost;
        int unavailableStatus;
        String lastProvider;
        int lastStatus;
        String failureCode;
        int attempts() { return bookRequests+actorRequests+chairRequests; }
        private final String token=System.getenv("BLOCKCHAIR_API_KEY");
        private static final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6))
                .followRedirects(HttpClient.Redirect.NEVER).build();

        Http(int bookLimit,int actorLimit,int chairLimit) {
            this.bookLimit=bookLimit;
            this.chairLimit=chairLimit;
            this.actorLimit=actorLimit;
        }
        @Override public JsonObject read(String url) throws IOException,InterruptedException {
            lastStatus=0;
            failureCode=null;
            boolean rawHeader=url.startsWith(ACTOR+"blockchain/getBlockHeader/");
            if (url.startsWith(BOOK)) {
                require(bookRequests<bookLimit,"BCHBlockExplorer request budget reached");
                bookRequests++;
            } else if (url.startsWith(CHAIR)) {
                require(chairRequests<chairLimit,"Blockchair request budget reached");
                chairRequests++;
                if (token!=null && !token.isBlank()) url+=(url.contains("?")?"&":"?")+"key="
                        + java.net.URLEncoder.encode(token.trim(),StandardCharsets.UTF_8);
            } else {
                require(url.startsWith(ACTOR) && actorRequests<actorLimit,"ActorForth request budget reached");
                actorRequests++;
            }
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(20);
            HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20))
                    .header("Accept","application/json").GET().build();
            lastProvider=req.uri().getHost();
            HttpResponse<java.io.InputStream> response;
            try { response=client.send(req,HttpResponse.BodyHandlers.ofInputStream()); }
            catch (javax.net.ssl.SSLException e) { failureCode="TLS_ERROR"; throw new IOException(lastProvider+" TLS error"); }
            catch (HttpTimeoutException e) { failureCode="REQUEST_TIMEOUT"; throw unavailable(); }
            catch (IOException e) { failureCode="CONNECTION_FAILED"; throw unavailable(); }
            try (var input = response.body()) {
                int status = response.statusCode();
                lastStatus=status;
                if (status!=200) failureCode="HTTP_"+status;
                if (status==408 || status==429 || status>=500) throw unavailable();
                if (status != 200) throw new IOException(req.uri().getHost()+" HTTP "+status);
                // ofInputStream returns as soon as headers arrive. Bound a stalled body too.
                var timer=BODIES.schedule(()->{
                    try { input.close(); } catch (IOException ignored) {}
                },deadline-System.nanoTime(),TimeUnit.NANOSECONDS);
                byte[] body;
                try {
                    int limit=rawHeader?1024:MAX_BYTES;
                    try { body=input.readNBytes(limit+1); }
                    catch (IOException e) {
                        failureCode=System.nanoTime()>=deadline?"BODY_TIMEOUT":"BODY_INTERRUPTED";
                        throw unavailable();
                    }
                    if (System.nanoTime()>=deadline) { failureCode="BODY_TIMEOUT"; throw unavailable(); }
                    if (body.length>limit) {
                        failureCode="RESPONSE_TOO_LARGE";
                        throw new IOException("Oversize BCH response");
                    }
                } finally { timer.cancel(false); }
                var parsed=JsonParser.parseString(new String(body,StandardCharsets.UTF_8));
                if (!rawHeader) return parsed.getAsJsonObject();
                require(parsed.isJsonPrimitive() && parsed.getAsJsonPrimitive().isString(),"Expected raw BCH header");
                var header=new JsonObject();
                header.add("rawHeader",parsed);
                return header;
            }
        }
        private BchProviders.Unavailable unavailable() {
            unavailableHost=lastProvider;
            unavailableStatus=lastStatus;
            return new BchProviders.Unavailable(lastProvider+" unavailable "+lastStatus);
        }
    }

    static Result compare(Get get) throws Exception {
        return BchProviders.verified(get,p->{
            Head tip=p.tip();
            Head current=tip;
            for (int i=0;i<3;i++) {
                var block=BchHistory.checkedBlock(p,current.height(),Set.of(),new HashMap<>());
                require(current.equals(block.head()),"BCH block changed");
                if (block.ids().size()>1) {
                    String id=block.ids().get(1);
                    var tx=BchTransfer.verify(p,current,id,null,false);
                    return new Result(tip,current,id,tx.outputs().size(),tx.total(),p.requests,p.names(),p.requestCounts());
                }
                current=new Head(current.height()-1,block.previous());
            }
            throw new IllegalArgumentException("No ordinary BCH transaction in bounded sample");
        });
    }

    static JsonObject data(JsonObject reply) {
        require(number(reply.getAsJsonObject("context"),"code")==200,"Blockchair rejected request");
        return reply.getAsJsonObject("data");
    }

    static long number(JsonObject obj,String field) {
        return obj.get(field).getAsBigDecimal().longValueExact();
    }
}
