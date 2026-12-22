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
        private final String token=System.getenv("BLOCKCHAIR_API_KEY");
        private static final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6))
                .followRedirects(HttpClient.Redirect.NEVER).build();

        Http(int bookLimit,int actorLimit,int chairLimit) {
            this.bookLimit=bookLimit;
            this.chairLimit=chairLimit;
            this.actorLimit=actorLimit;
        }
        @Override public JsonObject read(String url) throws IOException,InterruptedException {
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
            lastStatus=0;
            HttpResponse<java.io.InputStream> response;
            try { response=client.send(req,HttpResponse.BodyHandlers.ofInputStream()); }
            catch (javax.net.ssl.SSLException e) { throw new IOException(lastProvider+" TLS error"); }
            catch (IOException e) { throw unavailable(); }
            try (var input = response.body()) {
                int status = response.statusCode();
                lastStatus=status;
                if (status==408 || status==429 || status>=500) throw unavailable();
                if (status != 200) throw new IOException(req.uri().getHost()+" HTTP "+status);
                // ofInputStream returns as soon as headers arrive. Bound a stalled body too.
                var timer=BODIES.schedule(()->{
                    try { input.close(); } catch (IOException ignored) {}
                },deadline-System.nanoTime(),TimeUnit.NANOSECONDS);
                byte[] body;
                try {
                    body=input.readNBytes(MAX_BYTES+1);
                    if (System.nanoTime()>=deadline) throw unavailable();
                } finally { timer.cancel(false); }
                require(body.length <= MAX_BYTES,"Oversize provider response");
                return JsonParser.parseString(new String(body,StandardCharsets.UTF_8)).getAsJsonObject();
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
