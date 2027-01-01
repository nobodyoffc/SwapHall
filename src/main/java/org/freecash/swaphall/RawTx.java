package org.freecash.swaphall;

import java.util.*;
import static org.freecash.swaphall.Model.*;

/** A serialized BCH or DOGE transaction: its spent outpoints and its outputs. The caller checks the ID. */
record RawTx(List<Outpoint> inputs,List<BchTransfer.Output> outputs) {
    record Outpoint(String id,int index) {}

    static RawTx parse(byte[] b) { return parse(b,true); }
    /** {@code tokens}: BCH, where a CashTokens prefix may stand before an output's script. */
    static RawTx parse(byte[] b,boolean tokens) {
        var r=new Reader(b);
        r.skip(4);
        long n=r.varint();
        require(n>0 && n<100_000,"Invalid BCH input count");
        List<Outpoint> inputs=new ArrayList<>();
        for (long i=0;i<n;i++) {
            byte[] prev=r.bytes(32);
            reverse(prev);
            long index=r.uint32();
            r.skip(Math.toIntExact(r.varint()));
            r.skip(4);
            // A block reward spends no coin: its index is 0xffffffff.
            require(index<=Integer.MAX_VALUE || index==0xffffffffL,"Invalid prevout index");
            inputs.add(new Outpoint(HexFormat.of().formatHex(prev),(int)index));
        }
        long m=r.varint();
        require(m>0 && m<100_000,"Invalid BCH output count");
        List<BchTransfer.Output> outputs=new ArrayList<>();
        for (long i=0;i<m;i++) {
            long value=r.int64();
            require(value>=0,"Invalid BCH output value");
            byte[] script=r.bytes(Math.toIntExact(r.varint()));
            outputs.add(new BchTransfer.Output(value,HexFormat.of().formatHex(tokens?lockingScript(script):script)));
        }
        r.skip(4);
        require(r.at==b.length,"Trailing BCH transaction bytes");
        return new RawTx(List.copyOf(inputs),List.copyOf(outputs));
    }

    /**
     * What makes two DOGE transactions the same payment: the coins they spend, in order, and the outputs.
     * A miner can change the signatures' encoding, and so the ID, but nothing in here. The dealer app
     * computes the same digest.
     */
    static String print(byte[] raw) {
        var t=parse(raw,false);
        var s=new StringBuilder("in "+t.inputs.size());
        for (var i:t.inputs) s.append(' ').append(i.id()).append(':').append(i.index());
        s.append(" out ").append(t.outputs.size());
        for (var o:t.outputs) s.append(' ').append(o.units()).append(':').append(o.script());
        return digest(s.toString());
    }

    /**
     * The locking script of an output, without a CashTokens prefix: 0xef, the 32-byte category, a
     * bitfield, an optional commitment (length and bytes) and an optional amount. Other providers
     * report the script without it.
     */
    static byte[] lockingScript(byte[] field) {
        if (field.length==0 || (field[0]&0xff)!=0xef) return field;
        var r=new Reader(field);
        r.skip(1+32);
        int bits=(int)r.le(1);
        boolean commitment=(bits&0x40)!=0, nft=(bits&0x20)!=0, amount=(bits&0x10)!=0;
        require((bits&0x80)==0 && (nft || amount) && (!commitment || nft) && (bits&0x0f)<=2
                && (nft || (bits&0x0f)==0),"Invalid CashTokens prefix");
        if (commitment) {
            long n=r.varint();
            // The length limit is a consensus rule and has changed with upgrades; only the structure matters here.
            require(n>0,"Invalid CashTokens commitment");
            r.skip((int)n);
        }
        if (amount) {
            long units=r.compact();
            require(units>0,"Invalid CashTokens amount");
        }
        return Arrays.copyOfRange(field,r.at,field.length);
    }

    /**
     * The 80 bytes that each of {@code count} DOGE block hashes covers, out of whole headers one after
     * another. Where bit 8 of the version says so, the proof of merge mining follows: the other chain's
     * block reward and block ID, two branches with their positions, and the other chain's header.
     */
    static List<String> headers(byte[] b,int count) {
        var r=new Reader(b);
        List<String> out=new ArrayList<>();
        for (int i=0;i<count;i++) {
            int from=r.at;
            long version=r.uint32();
            r.skip(76);
            out.add(HexFormat.of().formatHex(b,from,r.at));
            if ((version&0x100)==0) continue;
            r.skip(4);
            // A block reward has an input, so a zero here marks SegWit's layout: witnesses follow the outputs.
            boolean witness=r.at+1<b.length && b[r.at]==0 && b[r.at+1]==1;
            if (witness) r.skip(2);
            long inputs=r.varint();
            for (long n=inputs;n>0;n--) { r.skip(36); r.skip(Math.toIntExact(r.varint())); r.skip(4); }
            for (long n=r.varint();n>0;n--) { r.skip(8); r.skip(Math.toIntExact(r.varint())); }
            if (witness) for (long n=inputs;n>0;n--)
                for (long items=r.varint();items>0;items--) r.skip(Math.toIntExact(r.varint()));
            r.skip(4+32);
            for (int branch=0;branch<2;branch++) { r.skip(Math.toIntExact(32*r.varint())); r.skip(4); }
            r.skip(80);
        }
        require(r.at==b.length,"Trailing block header bytes");
        return out;
    }

    private static void reverse(byte[] a) {
        for (int i=0,j=a.length-1;i<j;i++,j--) { byte t=a[i]; a[i]=a[j]; a[j]=t; }
    }

    private static final class Reader {
        final byte[] b;
        int at;
        Reader(byte[] b) { this.b=b; }
        void skip(int n) {
            require(n>=0 && at+n<=b.length,"Truncated BCH transaction");
            at+=n;
        }
        byte[] bytes(int n) {
            skip(n);
            return Arrays.copyOfRange(b,at-n,at);
        }
        long le(int n) {
            skip(n);
            long v=0;
            for (int i=n-1;i>=0;i--) v=v<<8|(b[at-n+i]&0xff);
            return v;
        }
        long uint32() { return le(4); }
        long int64() { return le(8); }
        long varint() {
            long v=compact();
            require(v>=0 && v<=b.length,"Invalid BCH length");
            return v;
        }
        long compact() {
            int first=(int)le(1);
            return first<0xfd?first:first==0xfd?le(2):first==0xfe?le(4):le(8);
        }
    }
}
