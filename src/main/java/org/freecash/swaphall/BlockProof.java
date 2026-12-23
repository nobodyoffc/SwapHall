package org.freecash.swaphall;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import static org.freecash.swaphall.Model.*;

/** Check header and transaction ordering against reported hashes. No proof of chain work. */
final class BlockProof {
    private BlockProof() {}
    private static byte[] reverse(byte[] bytes) {
        for (int i=0, j=bytes.length-1; i<j; i++,j--) {
            byte t=bytes[i]; bytes[i]=bytes[j]; bytes[j]=t;
        }
        return bytes;
    }

    private static byte[] little(String hash) {
        require(hex(hash),"Invalid hash");
        return reverse(HexFormat.of().parseHex(hash));
    }

    static String hash(byte[] bytes) {
        try {
            MessageDigest sha=MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(reverse(sha.digest(sha.digest(bytes))));
        } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    static String root(List<String> ids) {
        require(!ids.isEmpty() && new HashSet<>(ids).size()==ids.size(),"Missing or repeated transactions");
        List<String> level=ids;
        while (level.size()>1) {
            List<String> next=new ArrayList<>();
            for (int i=0;i<level.size();i+=2) {
                byte[] pair=ByteBuffer.allocate(64).put(little(level.get(i)))
                        .put(little(level.get(Math.min(i+1,level.size()-1)))).array();
                next.add(hash(pair));
            }
            level=next;
        }
        return level.get(0);
    }

    static String header(String version,String parent,String root,long time,long bits,long nonce) {
        return hash(headerBytes(version,parent,root,time,bits,nonce));
    }
    static byte[] headerBytes(String version,String parent,String root,long time,long bits,long nonce) {
        require(version.matches("[0-9a-fA-F]{8}") && time>0 && time<=0xffffffffL &&
                bits>0 && bits<=0xffffffffL && nonce>=0 && nonce<=0xffffffffL,"Invalid header");
        return ByteBuffer.allocate(80).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(Integer.parseUnsignedInt(version,16)).put(little(parent)).put(little(root))
                .putInt((int)time).putInt((int)bits).putInt((int)nonce).array();
    }

    /** The fields of a raw 80-byte header, with its hash. */
    record RawHeader(String hash,String parent,String root,long time) {}
    static RawHeader rawHeader(String hex) {
        require(hex!=null && hex.matches("[0-9a-fA-F]{160}"),"Invalid raw header");
        byte[] b=HexFormat.of().parseHex(hex);
        var f=HexFormat.of();
        return new RawHeader(hash(b),f.formatHex(reverse(Arrays.copyOfRange(b,4,36))),
                f.formatHex(reverse(Arrays.copyOfRange(b,36,68))),
                ByteBuffer.wrap(b,68,4).order(ByteOrder.LITTLE_ENDIAN).getInt()&0xffffffffL);
    }

    /** The Merkle root reached from a transaction ID, its position and its branch, lowest level first. */
    static String branch(String id,long pos,List<String> path) {
        require(pos>=0 && path.size()<=32 && pos<(1L<<path.size()),"Invalid Merkle branch");
        String at=id;
        for (String sibling:path) {
            boolean right=(pos&1)==1;
            at=hash(ByteBuffer.allocate(64).put(little(right?sibling:at)).put(little(right?at:sibling)).array());
            pos>>=1;
        }
        return at;
    }
}
