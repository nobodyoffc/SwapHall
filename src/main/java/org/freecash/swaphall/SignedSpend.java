package org.freecash.swaphall;

import core.crypto.KeyTools;
import core.fch.SchnorrSignature;
import shade.bitcoinj159.core.*;
import shade.bitcoinj159.params.MainNetParams;
import java.util.*;

import static org.freecash.swaphall.EvidenceAudit.*;

/** Verify existing compressed P2PKH spends only. Never construct or modify a transaction. */
final class SignedSpend {
    private static final HexFormat HEX = HexFormat.of();
    record Output(long amount, String script) {}
    record Spend(List<String> keys, List<Output> outputs, long fee) {
        String first() { return keys.get(0); }
        boolean only(String key) { return !keys.isEmpty() && keys.stream().allMatch(key::equals); }
    }

    static String fid(String key) {
        check(key != null && key.matches("0[23][0-9a-f]{64}"),"Invalid compressed public key");
        try {
            var point = ECKey.fromPublicOnly(HEX.parseHex(key)).getPubKeyPoint();
            check(!point.isInfinity() && point.isValid(),"Invalid public key");
            return KeyTools.pubkeyToFchAddr(key);
        } catch (RuntimeException e) { throw new Conflict("Invalid public key"); }
    }
    static String script(String key) {
        return "76a914" + HEX.formatHex(KeyTools.addrToHash160(fid(key))) + "88ac";
    }

    static Transaction decode(String id,String raw) {
        need(raw != null,"Missing transaction or previous output");
        need(raw.length() <= 2_000_000,"Transaction exceeds audit limit");
        try {
            byte[] bytes=HEX.parseHex(raw);
            check(BlockProof.hash(bytes).equals(id),"Transaction ID mismatch");
            Transaction tx=new Transaction(MainNetParams.get(),bytes);
            need(!tx.hasWitnesses(),"Unsupported transaction format");
            check(!tx.getInputs().isEmpty() && !tx.getOutputs().isEmpty()
                    && tx.getMessageSize()==bytes.length && Arrays.equals(bytes,tx.bitcoinSerialize()),
                    "Invalid transaction serialization");
            return tx;
        } catch (IllegalArgumentException | ProtocolException | IndexOutOfBoundsException e) {
            throw new Conflict("Malformed transaction");
        }
    }

    static List<Output> outputs(Transaction tx) {
        List<Output> outputs=new ArrayList<>();
        for (TransactionOutput out:tx.getOutputs()) {
            check(out.getValue().value>=0,"Negative output");
            outputs.add(new Output(out.getValue().value, HEX.formatHex(out.getScriptBytes())));
        }
        return List.copyOf(outputs);
    }

    static Spend verify(Transaction tx, Map<String,String> raw) {
        need(!tx.isCoinBase() && tx.getInputs().size()<=256,"Unsupported input count or block reward");
        Set<TransactionOutPoint> spent=new HashSet<>();
        List<String> keys=new ArrayList<>();
        long value=0;
        for (int i=0;i<tx.getInputs().size();i++) {
            TransactionInput in=tx.getInput(i);
            TransactionOutPoint ref=in.getOutpoint();
            check(spent.add(ref),"Repeated prevout");
            String id=ref.getHash().toString();
            Transaction parent=decode(id,raw.get(id));
            check(ref.getIndex()>=0 && ref.getIndex()<parent.getOutputs().size(),"Previous output not found");
            TransactionOutput prev=parent.getOutput(ref.getIndex());
            check(prev.getValue().value>=0,"Invalid previous output amount");
            byte[] unlock=in.getScriptBytes();
            need(unlock.length>=36,"Unsupported unlocking script");
            int size=Byte.toUnsignedInt(unlock[0]);
            need(size>=9 && size<=73 && unlock.length==size+35 && unlock[size+1]==33,
                    "Require one signature and one compressed key per input");
            need(unlock[size]==0x41,"Require ALL with fork ID on every input");
            byte[] pub=Arrays.copyOfRange(unlock,size+2,unlock.length);
            String key=HEX.formatHex(pub);
            String lock=HEX.formatHex(prev.getScriptBytes());
            need(lock.matches("76a914[0-9a-f]{40}88ac"),"Unsupported previous script");
            check(lock.equals(script(key)),"Public key does not spend previous output");
            // 0x41 commits to ordered outpoints, sequences and all outputs with fork ID zero.
            byte[] hash=tx.hashForWitnessSignature(i,prev.getScriptBytes(),prev.getValue(),(byte)0x41).getBytes();
            check(valid(hash,pub,Arrays.copyOfRange(unlock,1,size)),"Invalid input signature");
            keys.add(key);
            value=Math.addExact(value,prev.getValue().value);
        }
        List<Output> outputs=outputs(tx);
        for (Output out:outputs) value=Math.subtractExact(value,out.amount);
        check(value>=0,"Outputs exceed inputs");
        return new Spend(List.copyOf(keys),outputs,value);
    }

    private static boolean valid(byte[] hash, byte[] pub, byte[] signature) {
        try {
            if (signature.length==64) return SchnorrSignature.schnorr_verify(hash,pub,signature);
            var der=ECKey.ECDSASignature.decodeFromDER(signature);
            return der.isCanonical() && Arrays.equals(signature,der.encodeToDER()) && ECKey.verify(hash,der,pub);
        } catch (Exception e) { return false; }
    }
}
