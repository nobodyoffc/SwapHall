# SwapHall

Standalone Java 17 and Maven project for the SwapHall observation service. The initial pair is FCH/BCH. It signs no payout and takes no dealer's or customer's key. A deployed hall can relay payouts its dealers signed, and pay its own FAPI servers and its owner from its own key, each only when its operator turns that on.

**To run your own hall, follow the [Ubuntu guide](deploy/UBUNTU.md).** The [reference](deploy/REFERENCE.md) has the details. The rest of this page is for developers.

## Continuous monitoring

Stage 1 adds synchronization-aware BCH fallback and compact header checks for provider sampling. Dealer observation retains the existing transaction verification. See the [Ubuntu deployment guide](deploy/UBUNTU.md) for an in-place upgrade, rollback and the operation and incident tables. Use the same data directory to retain the original metric history.

Use the [Ubuntu deployment guide](deploy/UBUNTU.md) for the systemd user service, provider limits and recovery. Build with JDK 17 and the local FC-JDK dependency as described under **Run the trial**. From the project root run

```sh
mvn -o package
python3 -B deploy/package.py
java -jar target/swaphall.jar --check-monitor examples
java -jar target/swaphall.jar --monitor examples data/monitor
```

The example monitor config selects `PROVIDERS`. It continuously compares public tips and writes operational statistics. The first check starts immediately. To observe actual movements, configure `WATCH` with independently pinned public addresses, balances and checkpoints in a private configuration directory. Both modes expose a GET-only loopback dashboard at `/monitor`. Use `--monitor-once` with the same two directories to run a single scheduled round without a listener. It respects the persisted cooldown. Never run two processes on one state directory.

The file-based `--serve` demonstration and one-shot `--live-check` and `--observe-once` commands remain separate. The live check still requires exact tips. The continuous monitor performs a bounded common-height check before allowing a small lag.

## Provider monitoring reports

While the monitor runs, read the most recent 24 hours with `java -jar target/swaphall.jar --report --data data/monitor`. An independent `target/swaphall-report.jar` accepts the same options without `--report`. It needs the existing sibling `lib/` directory. See [Ubuntu reporting instructions](deploy/UBUNTU.md) for a small update that works with the original Ubuntu monitor.

```sh
java -jar target/swaphall-report.jar --data data/monitor --hours 6
java -jar target/swaphall-report.jar --data data/monitor --day 2026-12-22 --zone Asia/Shanghai --json
java -jar target/swaphall-report.jar --data data/monitor --html > provider-report.html
```

The report uses a single read-only SQLite snapshot of the metrics journal. It never opens the dealer ledger, connects to a provider or contacts the HTTP service. Counts cover retained completed rounds. For WATCH metrics add `--watch`. A successful read while catching up does not establish readiness to trade.

## Verify a recorded payment independently

`java -jar target/swaphall.jar --audit policy.json a.json b.json` checks one order from two saved provider archives without opening the hall database or contacting a provider. Append `8788` to serve that immutable JSON on a separate loopback GET endpoint for the debug apps. The path is `/audit/{payReference}`. No account, signing, recharge, relay or transaction upload is available. The audit process requires only public data.

The operator supplies a policy separately from both archives. Include the published `sid`, pinned owner FID in `owner`, `dealerFid`, `swapHallId`, `swapDealerDid` (exact supported document DID, which must be listed in the publication's `protocolDids`), input `network` (FCH or BCH), `txid`, numeric zero-based `output`, and checkpoint ranges `fch` and `bch`. Each range contains `start` (exclusive) and `tip` (inclusive), both objects with numeric `height` and lowercase display-order `hash`. Start before the first master, service and relevant payment history. Use independently checked checkpoints. For a payer-only BCH check, the FCH range, owner and DID may be absent. No service or settlement result can then be established.

Each archive has separate `fch` and `bch` objects. Within each supply a distinct `source` name, an ordered `blocks` array and a `raw` object mapping display-order txids to full hexadecimal transaction bytes. Every block requires height, eight-digit hex version, parent hash, integer time, bits and nonce, and all txids in original order. Supply both copies of every relevant raw transaction and its input parents, including spent outputs. For complete settlement scans include all raw transactions in the covered blocks. A missing raw transaction could conceal a competing outcome. The reader caps each archive at 32 MiB, each range at 10,000 blocks, each transaction at 1 MB and checked spends at 256 inputs.

- The [archive checker](src/main/java/org/freecash/swaphall/AuditArchive.java) compares both sources and recomputes header links, transaction roots and pinned tips. The [spend verifier](src/main/java/org/freecash/swaphall/SignedSpend.java) checks serialized input order, named prevouts, amounts, compressed P2PKH keys and every ALL+fork-ID signature using the existing BitcoinJ and FC-JDK verifiers. See the [BCH transaction digest specification](https://github.com/bitcoincashorg/bitcoincash.org/blob/master/spec/replay-protected-sighash.md). A matching input key cannot establish who controls an exchange account.
- The [service checker](src/main/java/org/freecash/swaphall/ServiceHistory.java) reads signed FEIP5V3 and FEIP6V1 metadata, owner, master, on-chain keys, linked hall, protocol DID and service state at inclusion. The temporary test profile uses `pair=["FCH","BCH"]`, `amm="x*y=k"`, unsigned decimal strings for `swapFee` and `hallFee` in basis points, `maxExecutionDelaySec` in seconds, and per-asset `limits`. Each limit specifies exactly `confirmations`, `feeRate` (base units per byte), `minOutput` and `exposureBps` as decimal strings. The customer pays the fee of a one-input transaction to them at `feeRate`, the settlement reference included: 260 bytes for a refund, 294 for a payout with change. The dealer pays for any further inputs. A payment whose refund would be below `minOutput` is dust the dealer keeps, and a payout below `minOutput` is refunded. Amounts are base units. This profile is provisional. Changes of operating keys, optional payment instructions and delegated operations require review.
- The [settlement checker](src/main/java/org/freecash/swaphall/SettlementAudit.java) recognizes one exact zero-value reference output, the authorized signer, one recipient, signer change and confirmation depth. It checks the original fixed fee on direct and Recovery refunds. The test profile requires a full-principal custody transfer. Competing outcomes or contradictory evidence are disputed. Missing data is unverified.

Results describe only the supplied range. An observed transfer does not prove fair AMM execution or finality. This tool cannot establish chain work, provider independence, FEIP11 resolution, CDD acceptance, unique global registration, history outside the checkpoints, or the identity of a person. It does not run consensus or compare prior audit runs for reorgs. Verify the provenance of the local files and operator pins separately. Never use a status to authorize an action.

## Check live providers once

After building, run `java -jar target/swaphall.jar --live-check`. No database, wallet, configuration file or API key is needed for this small public sample. No scanner is scheduled. The command writes no ledger entries and starts no HTTP server. FC-JDK may print transport diagnostics before the final JSON line.

- FCH uses FC-JDK over FUDP with one temporary transport identity, no wallet settings and no auto-recharge. The two BASE peers are `fapi.freecash.org:8500` and `fapi.cid.cash:8500`. Each receives at most four searches. Compare the tip, a recent non-coinbase output, its inclusion block and the result of an impossible negative-height query. The report includes the query counts and provider-reported charges. Upstream traffic may be billed.
- BCH queries [BCHBlockExplorer](https://bchblockexplorer.com/api/v2) first and ActorForth second over HTTPS. The sample compares tips, searches at most three blocks for an ordinary transaction, and checks its input references, outputs, scripts and amounts. The normal case takes six GETs. Each provider has a five-request limit for this command. The JSON fields `providers` and `requestCounts` identify the final pair and all attempts.
- Blockchair can replace one unavailable provider on a transport failure, HTTP 408, 429 or 5xx. The hall rechecks the entire requested interval with that pair, reusing successful responses only within the same run. Conflicts, partial pages, rejected certificates, missing records, wrong hashes and malformed data stop verification. There is no majority vote or single-provider mode.
- Redirects are disabled. Both live commands use public access by default. When supplied, the optional `BLOCKCHAIR_API_KEY` environment variable goes only to Blockchair. Keep it outside configuration files and source control. These one-shot tests do not establish operator permission or quotas for continuous use. The public Blockbook instance reports a Trezor-specific usage notice.
- A mismatch or missing sample produces a nonzero exit. If one network fails the other is still tested. A moving tip may produce an inconclusive comparison. A successful result establishes agreement only on the sampled public data. It does not prove provider independence, continuous coverage, the identity of a payer or authorization to transfer money.
- `COUNTED_EMPTY` means a confirmed empty search had code 404 with both `got` and `total` equal to zero. `UNVERIFIED_NOT_FOUND` flags an older or ambiguous response. This diagnostic alone never advances the ledger. Updating a local FC-JDK dependency does not deploy a fix on an upstream server.

## Read confirmed history once

Build as described below. Prepare a private configuration directory containing `hall.json` with the [example schema](examples/hall.json). Use actual public FIDs and lowercase mainnet BCH P2PKH CashAddr strings without the `bitcoincash:` prefix. Each dealer, vault and Recovery address must have the same key hash on both chains. The fictional examples intentionally fail live address validation. ActorForth and the backup can see the queried public addresses. BCHBlockExplorer receives block and transaction requests. Use only public test addresses you intend to disclose.

Set `start` to independently checked block heights and hashes just before the interval. Supply all six balances in integer base units at those exact blocks. The allowlist, identity, fees, starting balances and revision are operator inputs. This experiment cannot verify a historical service registration, prove key control or reconstruct the opening balances.

```sh
java -jar target/swaphall.jar --observe-once "$CONFIG_DIR" data/observations.db "$FCH_THROUGH" "$BCH_THROUGH"
```

- The two through heights are **inclusive**. Each run covers at most six new FCH blocks and three new BCH blocks from the last committed checkpoints. Equal heights recheck the anchors. Select boundaries that belong to the same observation round. No scheduling, retry loop, HTTP listener, wallet, recharge or transfer runs here.
- BCH runs before paid FAPI searches. BCHBlockExplorer supplies paginated blocks with transaction summaries. The hall checks the full transaction ID list and Merkle root, then matches watched input and output addresses locally. ActorForth supplies headers, ordered IDs and address histories. Compare the in-range transaction IDs per address, exact input references, previous output scripts and values, and ordered new outputs. Ignore pending transfers. If one source is unavailable, Blockchair supplies block and address dashboards plus transaction details. All required evidence must agree.
- This trial accepts up to 12 Blockbook pages per block, one complete ActorForth page per address and up to 100 entries per address when using Blockchair. The HTTP budgets per observation are 16 BCHBlockExplorer, 16 ActorForth and 12 Blockchair GETs. Larger reads pause. No automatic retry loop runs. On a successful verification, `bchProviders` names the pair. Request totals include failed attempts. An unavailable host with status zero indicates a transport error.
- FCH uses separate service and peer IDs on the two FUDP endpoints. Each peer supplies the anchor, headers, all credits and all spends in the interval, including already spent credits. Check the header hashes, transaction order, Merkle roots, input and output positions and block value totals. Require exact peer agreement on the normalized cash records even when no watched address is present. A coinbase-only range needs no spend search. A bare 404 never establishes coverage. Each service has a maximum of eight BASE searches with 100 rows per page. A query cap does not cap the provider's traffic fees.
- On success the final JSON line includes the saved checkpoints, observed balances and the first 100 eligible history entries per dealer. `COMPLETE` covers the requested range only. The script also reports elapsed milliseconds, HTTP attempts, FAPI search counts and the sum of reported FAPI charges. Handshakes and underlying network retransmissions are outside the application request counts. The two providers might share infrastructure. These checks do not establish full chain validity, provider independence, payer identity or settlement.
- An incomplete read exits nonzero and preserves both saved positions and the previous balances. On a quota error wait for the provider's quota to recover before retrying the same command. Investigate a fork before using a new checkpoint. Use one process per database. A separate database binding keeps file captures and live observations apart. No production order feed reads this database.

## Run the trial

Use a JDK 17 installation, Maven and the local Freeverse build of `fc:FC-JDK:1.0-SNAPSHOT`. Use the `claude/fapi-external-components` branch of [Freeverse](https://github.com/nobodyoffc/Freeverse); each release's `BUILD.json` names the exact commit. With a fresh Maven cache, install them from a sibling Freeverse checkout using `mvn -f ../Freeverse/pom.xml -pl FC-JDK -am install -DskipTests`, then omit `-o` on the first build. No changes to the Freeverse source or Android app are required.

```sh
cd /path/to/SwapHall
export JAVA_HOME=$(/usr/libexec/java_home -v 17)
mvn -o package
java -jar target/swaphall.jar --once examples data/trial.db
```

Keep `target/lib/` beside the JAR. The one-shot command prints JSON. Running it again against the same database should retain the same balances and feed positions. Tests use temporary SQLite databases and loopback ports. Some tests deliberately make scans fail and log a pause.

To run the HTTP service, generate a temporary local token and start the server from the same shell. The command below leaves the token available for the example requests.

```sh
export SWAPHALL_DEALER_TOKEN="$(openssl rand -hex 32)"
java -jar target/swaphall.jar --serve examples data/trial.db 8787 &
hall_pid=$!
```

```sh
base=http://127.0.0.1:8787
sid=2678bf082ba61d9c6a9923689ced793b8e6932a916653a395d5d75a831bb1931
txid=eccc5e222a07971e246d3581b0b99cb8442085a14e06d85ee0e5f3641811fb60
curl -s "$base/health"
curl -s "$base/dealers"
curl -s "$base/dealers/$sid/history?after=0&limit=10"
curl -s "$base/payments/FCH/$txid"
curl -s -H "Authorization: Bearer $SWAPHALL_DEALER_TOKEN" "$base/dealer/orders?after=0&limit=1"
curl -s -X POST -H "Content-Type: application/json" -d "{\"network\":\"FCH\",\"txid\":\"$txid\"}" "$base/payments/notify"
kill "$hall_pid"
unset SWAPHALL_DEALER_TOKEN
```

The server binds to 127.0.0.1 only. Without the environment token, the authenticated feed returns 401. With multiple configured dealers also select `SWAPHALL_DEALER_SID`. The Java API can take a distinct token per SID. Keep these development credentials local. This listener has no TLS or signed session protocol.

### Read-only Android integration

For file fixtures use `--serve examples data/trial.db 8787`. For a completed, closed `--observe-once` run, use the same hall.json and a copy of its checkpointed database with `java -jar target/swaphall.jar --serve-observations configDir data/watch.db 8787`. Replay opens one read-only SQLite transaction, requires a matching observation binding and complete coverage, rejects POST, preserves the recorded scan time and makes no provider calls. Restart it to pick up a new scan. Use `adb reverse tcp:8787 tcp:8787` for the local debug clients. Remove the mapping afterwards.

GET responses include `protocol=SwapHall/observation/1`, `hallId`, `mode` (CAPTURE or HISTORICAL) and `snapshotId`. This opaque ID changes on restart or movement of either tip. Observe both tips and require complete coverage and trading disabled throughout a refresh. Page metadata includes `dealerSid`, `ordersOnly`, the requested `after` and the total eligible row count for this dealer and filter across all pages. Sequence gaps are normal. Start at zero, follow nextAfter until hasMore is false and reject a mismatched total or changed snapshot. Discard a partial read. These consistency checks provide no independent proof of the underlying chain data, terms, payer or settlement.

## What to expect

The [example configuration](examples/hall.json) pins opening checkpoints, a hall SID, an owner allowlist and a single fictional revision for each dealer. The two [FCH](examples/fch.json) and [BCH](examples/bch.json) captures include transactions in both directions, a vault donation and an internal transfer. Amounts are integer base units.

| Observation | Expected value |
|---|---|
| Last fully scanned blocks | FCH 102 and BCH 201 |
| First eligible payment | 0.1 BCH, sequence 1 |
| Second eligible payment | 1,000 FCH, sequence 2 |
| Next public history event | 2.5 FCH donation, sequence 3 |
| Confirmed public reserves | 101,002.49999 FCH and 10.1 BCH |
| Customer settlement | Unverified, no real payout exists |

The transfer at FCH 102 spends the earlier credit. It moves funds to the vault, sends change to the dealer and costs 1,000 base units. The original order remains discoverable. Neither resulting output creates another order. Public reserves sum confirmed dealer and vault balances, exclude Recovery and can change before an event reaches the configured order depth. These values do not establish spendable funds or a guaranteed price.

| HTTP request | Behavior |
|---|---|
| `GET /health` | Coverage of the input captures, clock of last successful scan, both checkpoints and trading disabled |
| `GET /dealers` | Configured services, rates, balances and availability |
| `GET /dealers/{sid}/history` | Ordered credits including donations, review items, internal transfers and relevant scan boundaries |
| `GET /payments/{network}/{txid}` | Observed outputs, confirmation status, applicable fixed revision and expected MySwap references |
| `GET /dealer/orders` | Authenticated feed of eligible payment candidates for that token's SID |
| `POST /payments/notify` | Receipt only. Network and transaction ID only, with per-minute deduplication and a 60-request local limit |
| `POST /dealer/deliveries` | Disabled, returns 501 |

Both paged endpoints accept `after` and `limit` (1–100). Save the returned `nextAfter` only after storing all returned records. Positions are global and may skip numbers. Fetch through the end of a round before considering order. A hint cannot add an order or start a paid query. A reference identifies a possible settlement, never proof of payment.

## Light mode and data safety

- [HallScanner](src/main/java/org/freecash/swaphall/HallScanner.java) schedules no wallet-dependent work. The CLI checks both files every five seconds even without a connected phone. Append complete linked blocks and update the corresponding capture tip together. Use atomic file replacement.
- [Ledger](src/main/java/org/freecash/swaphall/Ledger.java) uses SQLite WAL and one transaction for both chain windows, checkpoints, movements, balances and feed positions. A missing page or gap suppresses the dealer feed. A short reorganization that both sources confirm and that touched no payment is rolled back and recorded. Any other conflicting checkpoint freezes scanning across restarts while public history remains visible. Keep the database for reconciliation. A changed configuration requires a separate trial database. Use one process per database.
- [Ordering tests](src/test/java/org/freecash/swaphall/OrderingTest.java) replay the FCH/BCH examples copied from the MySwap draft in [ordering-vectors.json](examples/ordering-vectors.json). Ordering preserves each chain's positions, compares the eligibility times of the two queue heads and gives FCH priority on ties.
- [FapiSource](src/main/java/org/freecash/swaphall/FapiSource.java) follows FapiServer light mode using FC-JDK's upstream BASE client. It queries watched births and spends separately, including spent outputs. It checks pagination, headers and the saved hash. Result sets of 10,000 or more pause this first implementation. No local Elasticsearch, full node or public FUDP listener is needed.
- The patched FC-JDK BASE returns explicit counts on a completed empty search and code 500 on an incomplete backend read. [FapiSource](src/main/java/org/freecash/swaphall/FapiSource.java) accepts only a first-page counted empty cash result directly. A bare legacy `NOT_FOUND` requires an independent source to agree on the entire window. A missing later page or contradictory counts always stop the scan. The calling application must supply independent providers and verify their coverage.

A host with an already connected FC-JDK light session can construct the read-only scanner and review candidate registrations. These calls are separate from the file-based CLI and may incur upstream fees. The host controls credentials, provider choice and any recharge policy.

```java
var scanner = HallScanner.light(ledger, settings, independentFchSource, bchHistorySource);
var fields = RegistrationCheck.review(ledger.config(), supportedDealerDid, settings::getUpstreamFapiClient);
var status = scanner.scan();
```

[RegistrationCheck](src/main/java/org/freecash/swaphall/RegistrationCheck.java) compares current FEIP5 fields with the allowlisted candidate, checks the hall link, dealer master, matching FCH and BCH address hashes, supplied DID and refund schedule. It cannot establish ownership, historical terms, FEIP11 resolution or control of BCH destinations. The local demo uses explicit fixtures and never contacts FC-JDK peers.

## Remaining work before live use

1. Qualify FAPI and independent FCH and BCH history providers with measured quotas, bounded backfill, completeness and freshness checks. The trial assumes complete normalized movements. It does not verify raw payer inputs or handle all mixed transactions.
2. Verify registrations and protocol DIDs from canonical history. Keep revisions at inclusion, monitor retired addresses, support reorganization recovery, and independently reconcile balances and all delivery links.
3. Add authenticated HTTPS sessions, replay protection, durable signed relay and reconciliation, followed by MySwap and MyCoins integration. Verify Recovery refunds and fee settlement before advertising availability. Keep signing on the dealer device.

The service is an independent project. It adds no SwapHall module to FC-JDK and no history upload endpoint to the dealer.

`java -jar swaphall.jar --registration CONFIG_DIR DEALER_DID` reads each watched dealer's current FEIP5 service and its key's FEIP6 master from both pinned FAPI servers and compares them with `hall.json` and the pinned SwapDealer document DID (`CURRENT_FIELDS_MATCH`, `MISMATCH`, `INACTIVE` or `MISSING` per server). It is read-only and exits non-zero unless every result matches; a match does not enable trading.

**Relay (owner-approved 2026-12-24).** With `SWAPHALL_RELAY=on` and a dealer token (`SWAPHALL_DEALER_TOKEN`) in `monitor.env`, the monitor accepts `POST /dealer/deliveries` on its loopback port: `{"network","order","action","rawTx"}` with the dealer's bearer token. It relays only a transaction that settles an order the hall observed for that dealer: every input signed by the dealer key of the sending chain, the order's `pay`, `refund` or `hold` reference as the one zero-value data output, one destination besides change to the dealer (the Recovery address for a hold, never the vault or Recovery otherwise), and no output below the chain's published `minOutput`. FCH goes through either pinned FAPI server's `broadcastTx`, BCH through the Electrum servers; the reply must be the transaction's ID. Every attempt is appended to `relays.jsonl` in the data folder. The dealer engine checks amounts and the customer destination to the unit before it hands the bytes over.

## License

[MIT](LICENSE). The packaged libraries in `lib/` keep their own licenses.
