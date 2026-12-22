package org.freecash.swaphall;

import com.google.gson.*;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.*;
import java.nio.file.*;
import java.util.*;

import static org.freecash.swaphall.Model.*;
import static org.freecash.swaphall.EvidenceAudit.*;

/** Two operator-supplied observations of the same bounded, independently pinned chain range. */
final class AuditArchive {
    record Header(long height, String version, String parent, long time, long bits, long nonce,
                  List<String> txids) {}
    record View(String source,List<Header> blocks,Map<String,String> raw) {}
    record Capture(View fch,View bch) {}
    record Range(Head start, Head tip) {}
    record At(Network network,long height,String hash,long time,int position,String id) {
        boolean before(At other) {
            return height<other.height || height==other.height && position<other.position;
        }
    }
    record Chain(Network network, Head tip, List<At> positions, Map<String,String> raw) {
        At find(String id) {
            return positions.stream().filter(a->a.id.equals(id)).findFirst()
                    .orElseThrow(()->new Missing("Input absent from supplied range"));
        }
        long depth(At at) { return tip.height()-at.height+1; }
        SignedSpend.Spend verify(At at) {
            return SignedSpend.verify(SignedSpend.decode(at.id,raw.get(at.id)),raw);
        }
        List<SignedSpend.Output> outputs(At at) {
            return SignedSpend.outputs(SignedSpend.decode(at.id,raw.get(at.id)));
        }
    }

    static Chain compare(Network network,Range pins,View a,View b) {
        need(pins!=null && pins.start!=null && pins.tip!=null && a!=null && b!=null,
                "Missing paired "+network+" history or checkpoints");
        need(a.source!=null && !a.source.isBlank() && b.source!=null && !b.source.isBlank()
                && !a.source.trim().equalsIgnoreCase(b.source.trim()),"Two different sources required");
        need(a.blocks!=null && b.blocks!=null && a.raw!=null && b.raw!=null,"Missing evidence");
        long length=pins.tip.height()-pins.start.height();
        need(length>0 && length<=10000 && a.blocks.size()==length && b.blocks.size()==length,
                "Incomplete or oversized block range");
        check(a.blocks.equals(b.blocks),"Provider block evidence differs");
        Map<String,String> shared=new HashMap<>();
        for (var item:a.raw.entrySet()) {
            String id=item.getKey(), other=b.raw.get(id);
            if (other==null) continue;
            check(hex(id) && other.equalsIgnoreCase(item.getValue()),"Provider transaction bytes differ");
            shared.put(id,other);
        }
        Head cursor=pins.start;
        List<At> entries=new ArrayList<>();
        Set<String> ids=new HashSet<>();
        for (Header header:a.blocks) {
            check(header.height==cursor.height()+1 && cursor.hash().equals(header.parent),"Broken header link");
            need(header.txids!=null && !header.txids.isEmpty(),"Missing transaction list");
            String hash=BlockProof.header(header.version,header.parent,BlockProof.root(header.txids),
                    header.time,header.bits,header.nonce);
            int index=0;
            for (String id:header.txids) {
                check(hex(id) && ids.add(id),"Repeated or invalid transaction ID");
                entries.add(new At(network,header.height,hash,header.time,index++,id));
            }
            cursor=new Head(header.height,hash);
        }
        check(cursor.equals(pins.tip),"Merkle root or pinned checkpoint mismatch");
        return new Chain(network,cursor,List.copyOf(entries),Map.copyOf(shared));
    }

    static <T> T read(Path path,Class<T> type) throws IOException {
        need(Files.isRegularFile(path) && Files.size(path)<=32*1024*1024,"Missing or oversized evidence file");
        return JSON.fromJson(parse(Files.readString(path)),type);
    }

    // Reject duplicate object keys before Gson could silently replace a fee or destination.
    static JsonObject parse(String text) {
        try (JsonReader reader=new JsonReader(new StringReader(text))) {
            scan(reader,0);
            check(reader.peek()==JsonToken.END_DOCUMENT,"Trailing evidence data");
            return JsonParser.parseString(text).getAsJsonObject();
        } catch (IOException | IllegalStateException | JsonParseException e) {
            throw new Conflict("Malformed evidence JSON");
        }
    }
    private static void scan(JsonReader reader,int depth) throws IOException {
        need(depth<32,"Evidence nesting limit");
        switch (reader.peek()) {
            case BEGIN_OBJECT -> {
                Set<String> keys=new HashSet<>();
                reader.beginObject();
                while (reader.hasNext()) {
                    check(keys.add(reader.nextName()),"Repeated JSON field");
                    scan(reader,depth+1);
                }
                reader.endObject();
            }
            case BEGIN_ARRAY -> {
                reader.beginArray();
                while (reader.hasNext()) scan(reader,depth+1);
                reader.endArray();
            }
            case NUMBER -> check(reader.nextString().matches("0|[1-9][0-9]{0,18}"),"Invalid integer");
            case STRING, BOOLEAN, NULL -> reader.skipValue();
            default -> throw new Conflict("Unexpected JSON token");
        }
    }
}
