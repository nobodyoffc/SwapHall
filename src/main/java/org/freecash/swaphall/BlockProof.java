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
        require(version.matches("[0-9a-fA-F]{8}") && time>0 && time<=0xffffffffL &&
                bits>0 && bits<=0xffffffffL && nonce>=0 && nonce<=0xffffffffL,"Invalid header");
        return hash(ByteBuffer.allocate(80).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(Integer.parseUnsignedInt(version,16)).put(little(parent)).put(little(root))
                .putInt((int)time).putInt((int)bits).putInt((int)nonce).array());
    }
}
