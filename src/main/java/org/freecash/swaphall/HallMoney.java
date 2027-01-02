package org.freecash.swaphall;

import com.google.gson.*;
import core.crypto.KeyTools;
import core.fch.SchnorrSignature;
import data.feipData.ServiceHistory;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.function.Function;
import shade.bitcoinj159.core.*;
import shade.bitcoinj159.params.MainNetParams;
import shade.bitcoinj159.script.ScriptBuilder;

import static org.freecash.swaphall.Model.*;

/**
 * What the hall does with the money at its own key's address, the callers' top-ups and the hall fees
 * (FBSP2V6, "The hall's own money"). Off unless the operator writes {@code payments.json}. It makes two
 * kinds of payment and no other: a FAPI server's published minimum payment, to a server the operator
 * allowed, and the rest above the operator's threshold, to the owner the chain names for the hall.
 *
 * <p>One payment at a time. Its bytes are saved before they are sent, and only they are sent again, until
 * the payment is as deep as the longest reorganization the hall follows by itself. Nothing here touches a
 * ledger, an order or a dealer's money, and relaying never waits for it.
 */
final class HallMoney implements ReadSession.Account {
    /** A server is paid when the hall's credit there is below its minimum payment divided by this: 1%. */
    static final long LOW_SHARE=100;
    /** A server asking for more than 0.1 FCH at once is not paid. */
    static final long MAX_SERVER_PAYMENT=10_000_000;
    /** A server is paid at most once a day, whatever credit it reports. */
    static final long SERVER_PAUSE=86_400;
    /** A mined payment a server never credited stops further ones to it for this long. */
    static final long UNCREDITED=7*86_400, CREDIT_LATE=3600, UNMINED_LATE=2*3600, CHECK_EVERY=3600;
    static final int MAX_INPUTS=200;
    /** The largest input this signer makes: outpoint 36, length 1, signature 73, key 34, sequence 4. */
    private static final int INPUT=148;

    // --- the operator's settings

    /** In units: the owner is paid once the address holds {@code from}, and {@code keep} stays. */
    record Share(long from,long keep) {
        Share { require(from>0 && keep>=0 && keep<from,"An owner's threshold must be above what is kept"); }
    }
    record Settings(List<String> fapi,Map<Network,Share> owner) {
        static Settings parse(JsonObject json,Set<Network> networks) {
            require(Set.of("fapi","owner").containsAll(json.keySet()),"Unexpected payment settings");
            List<String> hosts=new ArrayList<>();
            if (json.has("fapi")) for (var e:json.getAsJsonArray("fapi")) {
                String host=e.getAsString();
                require(ReadSession.FAPI.containsKey(host) && !hosts.contains(host),"Not one of the hall's FAPI servers: "+host);
                hosts.add(host);
            }
            Map<Network,Share> shares=new EnumMap<>(Network.class);
            if (json.has("owner")) for (var e:json.getAsJsonObject("owner").entrySet()) {
                Network n=Network.valueOf(e.getKey());
                require(networks.contains(n),"The hall serves no pair with "+n);
                var o=e.getValue().getAsJsonObject();
                require(o.keySet().equals(Set.of("from","keep")),"An owner's share has the fields from and keep");
                shares.put(n,new Share(units(o.get("from")),units(o.get("keep"))));
            }
            return new Settings(List.copyOf(hosts),Collections.unmodifiableMap(shares));
        }
        private static long units(JsonElement e) {
            require(e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() && e.getAsString().matches("(0|[1-9][0-9]{0,9})(\\.[0-9]{1,8})?"),
                    "Write amounts in coins as text, such as \"0.5\"");
            return new BigDecimal(e.getAsString()).movePointRight(8).longValueExact();
        }
        boolean off() { return fapi.isEmpty() && owner.isEmpty(); }
    }
    /** The settings beside the hall's configuration, or null when the operator wrote none. */
    static Settings read(Path dir,Set<Network> networks) throws Exception {
        Path file=dir.resolve("payments.json");
        if (!Files.exists(file)) return null;
        var s=Settings.parse(AuditArchive.read(file,JsonObject.class),networks);
        return s.off()?null:s;
    }

    // --- what it asks of the chains and the servers

    /** A mined coin of the hall's address that nothing has spent. */
    record Coin(String txid,int index,long units,long height) {
        String id() { return txid+":"+index; }
    }
    record Spent(String txid,long height) {}
    /** {@code credit}: the hall key's balance there, null if unknown. {@code refused}: it answered that the credit is used up. */
    record Server(String fid,long minimum,Long credit,boolean refused) {}
    interface Source extends AutoCloseable {
        List<Coin> coins(Network n) throws Exception;
        /** Of these coins, those a transaction in a block has spent. */
        Map<String,Spent> spent(Network n,List<String> coins) throws Exception;
        byte[] tx(Network n,String txid) throws Exception;
        /** One pinned server, asked under the hall key. */
        Server server(String host) throws Exception;
        List<ServiceHistory> history(String sid) throws Exception;
        String send(Network n,String raw) throws Exception;
        @Override void close();
    }
    interface Opener { Source open() throws Exception; }

    // --- what it remembers

    static final class Pending {
        Network network;
        /** {@code fapi} or {@code owner}. */
        String kind, txid, hex;
        List<String> coins=new ArrayList<>();
        /** What each server host, or the owner, gets. */
        Map<String,Long> paid=new TreeMap<>();
        long fee, sentAt;
        boolean mined;
    }
    /** A payment a server has not credited yet. */
    static final class Awaited { long paid, before, since, settled; }
    static final class State {
        Pending pending;
        long checked;
        Map<String,Long> credit=new TreeMap<>(), minimum=new TreeMap<>(), lastPaid=new TreeMap<>(), holds=new TreeMap<>();
        Map<String,Awaited> awaited=new TreeMap<>();
        List<String> problems=new ArrayList<>();
    }

    private final Settings settings;
    private final List<Config> pairs;
    private final byte[] key;
    private final ECKey signer;
    private final String fid, script;
    private final Path file, log;
    private final Opener opener;
    /** The block the hall has read a chain up to, or null while it can't vouch for that chain. */
    private final Function<Network,Long> tips;
    private final State state;
    private volatile boolean refused;
    private volatile Map<String,Object> shown=Map.of();

    HallMoney(Settings settings,Collection<Config> pairs,byte[] key,Path data,Opener opener,Function<Network,Long> tips) throws IOException {
        this.settings=settings;
        this.pairs=List.copyOf(pairs);
        this.key=key.clone();
        this.opener=opener;
        this.tips=tips;
        signer=ECKey.fromPrivate(key);
        fid=KeyTools.pubkeyToFchAddr(HexFormat.of().formatHex(signer.getPubKey()));
        script=Relay.p2pkh(fid);
        for (Config c:this.pairs) for (Network n:c.networks())
            require(!c.watches(n).containsKey(RegistrationCheck.address(n,fid)),"The hall key is also a dealer's address");
        // By key: what one key has sent says nothing about another.
        file=data.resolve("payments-"+fid+".json");
        log=data.resolve("payments.jsonl");
        state=load();
        show();
    }
    String fid() { return fid; }

    // --- the hall key's credit, for the sessions that read under it

    @Override public byte[] key() { return key.clone(); }
    /** The hall reads under its own key while the servers take it, and as before when its credit is used up. */
    @Override public boolean usable() { return !settings.fapi().isEmpty() && !refused; }
    @Override public void refused() { refused=true; }

    private State load() throws IOException {
        if (!Files.exists(file)) return new State();
        try {
            var s=JSON.fromJson(Files.readString(file),State.class);
            if (s==null) throw new IOException("empty");
            return s;
        } catch (IOException | RuntimeException e) {
            // It may hold a payment already sent: never start over.
            throw new IOException("The record of the hall's own payments is unreadable: "+file,e);
        }
    }
    private void save() throws IOException {
        Path tmp=file.resolveSibling(file.getFileName()+".tmp");
        Files.writeString(tmp,JSON.toJson(state));
        try (var c=FileChannel.open(tmp,StandardOpenOption.WRITE)) { c.force(true); }
        Files.move(tmp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        show();
    }

    // --- one look

    /** Follows the payment on its way, or once an hour looks whether one is due. Returns what is wrong, for the log. */
    synchronized List<String> step(long now) throws IOException {
        var s=state;
        if (s.pending==null && s.problems.isEmpty() && s.checked>0 && now>=s.checked && now-s.checked<CHECK_EVERY) return List.of();
        // Bytes the disk did not take last time are not sent before it has.
        if (s.pending!=null) save();
        s.problems=new ArrayList<>();
        try (Source source=opener.open()) {
            servers(source,now);
            if (s.pending!=null) follow(source,now);
            // A chain the hall can't vouch for yet is looked at next time, not in an hour.
            if (s.pending==null && !look(source,now)) s.checked=0; else s.checked=now;
        } catch (Exception e) { problem("The hall's own payments were not looked at in full ("+why(e)+")"); }
        save();
        return List.copyOf(s.problems);
    }
    private void problem(String text) { state.problems.add(text); }
    private static String why(Exception e) {
        return e instanceof IllegalArgumentException || e instanceof IOException?String.valueOf(e.getMessage()):e.getClass().getSimpleName();
    }

    private void servers(Source source,long now) {
        boolean any=false;
        for (String host:settings.fapi()) {
            try {
                Server v=source.server(host);
                require(v.fid().equals(ReadSession.FAPI.get(host).peer()),host+" publishes another payment address: not paid");
                state.minimum.put(host,v.minimum());
                any|=v.refused();
                if (v.credit()!=null) state.credit.put(host,v.credit());
                var a=state.awaited.get(host);
                if (a==null) continue;
                if (v.credit()!=null && v.credit()-a.before>=a.paid/2) state.awaited.remove(host);
                else if (a.settled>0 && now-a.settled>=UNCREDITED) state.awaited.remove(host);
                else if (a.settled>0 && now-a.settled>=CREDIT_LATE)
                    problem(host+" has not credited a mined payment of "+coins(a.paid)+" FCH: it is not paid again until it has, or for a week");
            } catch (Exception e) {
                // Its last minimum may be out of date, so it isn't paid now.
                state.minimum.remove(host);
                problem(host+" was not read ("+why(e)+")");
            }
        }
        refused=any;
    }

    /** Returns whether every chain could be looked at. */
    private boolean look(Source source,long now) {
        boolean all=true;
        Set<Network> wanted=EnumSet.noneOf(Network.class);
        if (!settings.fapi().isEmpty()) wanted.add(Network.FCH);
        wanted.addAll(settings.owner().keySet());
        String owner=null;
        for (Network n:wanted) {
            if (state.pending!=null) return true;
            Long tip=tips.apply(n);
            if (tip==null) { all=false; continue; }   // Behind, paused or frozen: the hall's status says so.
            try {
                List<Coin> deep=new ArrayList<>();
                long held=0;
                for (Coin c:source.coins(n)) {
                    held=Math.addExact(held,c.units());
                    if (c.height()>0 && tip-c.height()+1>=Monitor.maxRollback(n)) deep.add(c);
                }
                deep.sort(Comparator.comparingLong(Coin::units).reversed().thenComparing(Coin::id));
                if (deep.size()>MAX_INPUTS) deep=deep.subList(0,MAX_INPUTS);
                state.holds.put(n.name(),held);
                if (n==Network.FCH && payServers(source,deep,now)) return true;
                var share=settings.owner().get(n);
                if (share==null || sum(deep)<share.from()) continue;
                if (owner==null) owner=owner(source);
                if (payOwner(source,n,share,owner,deep,now)) return true;
            } catch (Exception e) { problem("The hall's "+n+" was not looked at ("+why(e)+")"); }
        }
        return all;
    }

    /** Pays every server whose credit is low, or as many as the coins cover, the lowest first. */
    private boolean payServers(Source source,List<Coin> coins,long now) throws Exception {
        List<String> due=new ArrayList<>();
        for (String host:settings.fapi()) {
            Long min=state.minimum.get(host), credit=state.credit.get(host);
            if (min==null || credit==null || credit>=Math.max(1,min/LOW_SHARE) || state.awaited.containsKey(host)) continue;
            if (min<=0 || min>MAX_SERVER_PAYMENT) { problem(host+" asks for "+coins(min)+" FCH at once: not paid automatically"); continue; }
            Long last=state.lastPaid.get(host);
            if (last!=null && now>=last && now-last<SERVER_PAUSE) { problem(host+" used up a payment within a day: paid again tomorrow"); continue; }
            due.add(host);
        }
        due.sort(Comparator.comparingLong(state.credit::get));
        for (int n=due.size();n>0;n--) {
            Map<String,Long> paid=new LinkedHashMap<>();
            List<SignedSpend.Output> outputs=new ArrayList<>();
            for (String host:due.subList(0,n)) {
                paid.put(host,state.minimum.get(host));
                outputs.add(new SignedSpend.Output(state.minimum.get(host),Relay.p2pkh(ReadSession.FAPI.get(host).peer())));
            }
            long owed=paid.values().stream().mapToLong(Long::longValue).sum();
            List<Coin> use=new ArrayList<>();
            for (Coin c:coins) {
                if (sum(use)>=owed+fee(Network.FCH,use.size(),n+1)) break;
                use.add(c);
            }
            if (use.isEmpty() || sum(use)<owed+fee(Network.FCH,use.size(),n)) continue;
            pay(source,Network.FCH,"fapi",use,outputs,sum(use)-owed-fee(Network.FCH,use.size(),n+1),paid,now);
            return true;
        }
        if (!due.isEmpty()) problem("No FCH for "+String.join(" and ",due)+": hall fees or a deposit to "+fid+" will pay. The hall reads on free credit meanwhile");
        return false;
    }

    /** Sends the owner everything above the float. All coins are spent, so many small ones become one. */
    private boolean payOwner(Source source,Network n,Share share,String owner,List<Coin> coins,long now) throws Exception {
        boolean change=share.keep()>=minOutput(n);
        long fee=fee(n,coins.size(),change?2:1), amount=sum(coins)-(change?share.keep():0)-fee;
        // The network takes at most 1%.
        if (amount<minOutput(n) || amount<Math.multiplyExact(100L,fee)) {
            problem("Sending "+n+" to the owner would cost more than 1%: raise its threshold");
            return false;
        }
        pay(source,n,"owner",coins,List.of(new SignedSpend.Output(amount,Relay.p2pkh(owner))),change?share.keep():0,Map.of(owner,amount),now);
        return true;
    }

    /** The FID that published the hall. Both FCH sources must agree, and the hall must still run under this key. */
    private String owner(Source source) throws Exception {
        var revisions=FeeTerms.owned(source.history(pairs.get(0).hallId()));
        var last=revisions.get(revisions.size()-1);
        String owner=last.getSigner(), named=last.getDealerPubkey();
        require(named!=null && named.equalsIgnoreCase(HexFormat.of().formatHex(signer.getPubKey())),"the hall's service names another key");
        FchHistory.validateAddress(owner);
        require(!owner.equals(fid),"the hall's owner is the hall key itself");
        // There it would look like a customer's payment.
        for (Config c:pairs) require(!c.watches(Network.FCH).containsKey(owner),"the hall's owner is also a dealer's address");
        return owner;
    }

    private void pay(Source source,Network n,String kind,List<Coin> coins,List<SignedSpend.Output> outputs,long change,
                     Map<String,Long> paid,long now) throws Exception {
        List<SignedSpend.Output> all=new ArrayList<>(outputs);
        if (change>=minOutput(n)) all.add(new SignedSpend.Output(change,script));
        var p=new Pending();
        p.network=n;
        p.kind=kind;
        p.hex=sign(n,coins,all);
        p.txid=BlockProof.hash(HexFormat.of().parseHex(p.hex));
        p.sentAt=now;
        p.fee=sum(coins)-all.stream().mapToLong(SignedSpend.Output::amount).sum();
        p.paid.putAll(paid);
        for (Coin c:coins) p.coins.add(c.id());
        state.pending=p;
        if (kind.equals("fapi")) for (var e:paid.entrySet()) {
            var a=new Awaited();
            a.paid=e.getValue();
            a.before=state.credit.get(e.getKey());
            a.since=now;
            state.awaited.put(e.getKey(),a);
            state.lastPaid.put(e.getKey(),now);
        }
        save();   // Before it is sent: whatever happens next, only these bytes go out.
        record("SIGNED",p.txid,now);
        send(source,p);
    }
    private void send(Source source,Pending p) {
        // Refused where it is already known: only a block settles it.
        try { source.send(p.network,p.hex); }
        catch (Exception e) { System.err.println("The hall's payment "+p.txid+" was not taken ("+why(e)+"). It is sent again"); }
    }

    private void follow(Source source,long now) throws Exception {
        var p=state.pending;
        Long tip=tips.apply(p.network);
        if (tip==null) return;
        var spent=source.spent(p.network,p.coins);
        Spent own=null, other=null;
        for (Spent x:new HashSet<>(spent.values())) {
            boolean same=x.txid().equals(p.txid) || p.network==Network.DOGE
                    && RawTx.print(source.tx(p.network,x.txid())).equals(RawTx.print(HexFormat.of().parseHex(p.hex)));
            if (same) own=x; else if (other==null || x.height()<other.height()) other=x;
        }
        Spent found=own!=null?own:other;
        boolean deep=found!=null && tip-found.height()+1>=Monitor.maxRollback(p.network);
        p.mined=own!=null;
        if (deep) {
            for (String host:p.paid.keySet()) {
                var a=state.awaited.get(host);
                if (a==null) continue;
                if (own!=null) a.settled=now;
                else { state.awaited.remove(host); state.lastPaid.remove(host); }
            }
            state.pending=null;
            record(own!=null?"SETTLED":"REPLACED",found.txid(),now,p);
            if (own==null) problem("Another transaction spent the hall's "+p.network+". Who else holds the hall key?");
        } else if (found==null && p.network==Network.FCH && !schnorr(p.hex)) {
            // An earlier version signed FCH with ECDSA. No FCH block can hold that, so its coins are free again.
            for (String host:p.paid.keySet()) { state.awaited.remove(host); state.lastPaid.remove(host); }
            state.pending=null;
            record("DROPPED",p.txid,now,p);
            System.err.println("The hall's payment "+p.txid+" can't be mined: FCH takes only Schnorr signatures. It is signed again");
        } else if (found==null) {
            send(source,p);
            if (now-p.sentAt>=UNMINED_LATE) problem("The hall's payment "+p.txid+" is still not mined");
        }
    }

    // --- the transaction

    /** The published network fee of the dealers here: the chain's own terms, kept by every payout the hall relays. */
    private long rate(Network n) {
        return pairs.stream().filter(c->c.networks().contains(n)).flatMap(c->c.dealers().stream()).mapToLong(d->d.side(n).feeRate()).max().orElseThrow();
    }
    private long minOutput(Network n) {
        return pairs.stream().filter(c->c.networks().contains(n)).flatMap(c->c.dealers().stream()).mapToLong(d->d.side(n).minOutput()).max().orElseThrow();
    }
    long fee(Network n,int inputs,int outputs) { return Math.multiplyExact(rate(n),10L+(long)INPUT*inputs+34L*outputs); }

    /**
     * Spends these coins of the hall key, each signature over the whole transaction. On FCH and BCH it covers the
     * coin's amount too; DOGE's does not, so there every amount must come from the coin's own transaction bytes.
     */
    String sign(Network n,List<Coin> coins,List<SignedSpend.Output> outputs) {
        require(!coins.isEmpty() && coins.size()<=MAX_INPUTS && !outputs.isEmpty(),"Invalid payment");
        require(coins.stream().map(Coin::id).distinct().count()==coins.size(),"Repeated coin");
        long fee=sum(coins);
        for (var o:outputs) {
            require(o.amount()>=minOutput(n),"An output below the minimum");
            fee=Math.subtractExact(fee,o.amount());
        }
        // Too small a change goes to the miners; anything more would be a mistake.
        require(fee>=fee(n,coins.size(),outputs.size()) && fee<fee(n,coins.size(),outputs.size()+1)+minOutput(n),"Wrong network fee");
        var tx=new Transaction(MainNetParams.get());
        tx.setVersion(n==Network.DOGE?1:2);
        for (Coin c:coins) tx.addInput(new TransactionInput(MainNetParams.get(),tx,new byte[0],
                new TransactionOutPoint(MainNetParams.get(),c.index(),Sha256Hash.wrap(c.txid()))));
        for (var o:outputs) tx.addOutput(new TransactionOutput(MainNetParams.get(),tx,
                shade.bitcoinj159.core.Coin.valueOf(o.amount()),HexFormat.of().parseHex(o.script())));
        byte[] lock=HexFormat.of().parseHex(script);
        byte type=(byte)(n==Network.DOGE?0x01:0x41);
        for (int i=0;i<coins.size();i++) {
            var hash=n==Network.DOGE?tx.hashForSignature(i,lock,type)
                    :tx.hashForWitnessSignature(i,lock,shade.bitcoinj159.core.Coin.valueOf(coins.get(i).units()),type);
            // FCH nodes take only Schnorr signatures, BCH nodes both kinds, DOGE nodes only ECDSA.
            byte[] plain=n==Network.DOGE?signer.sign(hash).toCanonicalised().encodeToDER()
                    :SchnorrSignature.schnorr_sign(hash.getBytes(),signer.getPrivKey());
            byte[] sig=Arrays.copyOf(plain,plain.length+1);
            sig[plain.length]=type;
            require(SignedSpend.valid(hash.getBytes(),signer.getPubKey(),plain),"The signature does not verify");
            tx.getInput(i).setScriptSig(new ScriptBuilder().data(sig).data(signer.getPubKey()).build());
        }
        byte[] raw=tx.bitcoinSerialize();
        require(raw.length*rate(n)<=fee,"The payment is larger than its fee assumes");
        return HexFormat.of().formatHex(raw);
    }
    /** Whether every input is signed as an FCH node asks: 64 bytes of Schnorr and the hash type. */
    private static boolean schnorr(String hex) {
        return SignedSpend.decode(BlockProof.hash(HexFormat.of().parseHex(hex)),hex).getInputs().stream()
                .allMatch(i->i.getScriptBytes().length>0 && i.getScriptBytes()[0]==65);
    }
    private static long sum(List<Coin> coins) { return coins.stream().mapToLong(Coin::units).reduce(0,Math::addExact); }
    static String coins(long units) { return BigDecimal.valueOf(units,8).stripTrailingZeros().toPlainString(); }

    // --- for the operator

    private void record(String event,String txid,long now) throws IOException { record(event,txid,now,state.pending); }
    private void record(String event,String txid,long now,Pending p) throws IOException {
        Map<String,Object> line=new LinkedHashMap<>();
        line.put("time",now);
        line.put("event",event);
        line.put("network",p.network.name());
        line.put("kind",p.kind);
        line.put("txid",txid);
        line.put("paid",p.paid);
        line.put("networkFee",p.fee);
        Files.writeString(log,JSON.toJson(line)+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND,StandardOpenOption.SYNC);
    }
    /** For the server's own status page: amounts in units. Never the key, and no wallet can ask for it. */
    Map<String,Object> status() { return shown; }
    private void show() {
        var s=state;
        Map<String,Object> out=new LinkedHashMap<>();
        out.put("address",fid);
        out.put("checkedAt",s.checked);
        out.put("holds",new TreeMap<>(s.holds));
        out.put("credit",new TreeMap<>(s.credit));
        out.put("minimumPayment",new TreeMap<>(s.minimum));
        if (s.pending!=null) {
            Map<String,Object> p=new LinkedHashMap<>();
            p.put("network",s.pending.network.name());
            p.put("kind",s.pending.kind);
            p.put("txid",s.pending.txid);
            p.put("paid",new TreeMap<>(s.pending.paid));
            p.put("mined",s.pending.mined);
            out.put("pending",p);
        }
        out.put("problems",List.copyOf(s.problems));
        shown=out;
    }
}
