# SwapHall reference

Details for running a hall. To set one up, follow [the Ubuntu guide](UBUNTU.md).

## Monitor settings and states

The editable config is `~/swaphall-monitor/config/monitor.json`. `--setup` writes

```json
{"mode":"WATCH","intervalSeconds":60,"bchIntervalSeconds":120,"port":8787}
```

Without `config/hall.json`, the installer writes `{"mode":"PROVIDERS","intervalSeconds":180,"port":8787}`: it only compares the public sources' tips and watches no dealer.

Allowed intervals are 60–1800 seconds after each round. The interval paces the rounds and FCH. An optional `bchIntervalSeconds` (from the round interval up to 3,600) reads BCH less often: a round in which BCH is not due records `NOT_DUE` for BCH and sends it no request, and BCH is read in every round while it is behind or after a failed read. The owner's trial cadence is confirmations × block time / 5: `{"mode":"WATCH","intervalSeconds":360,"bchIntervalSeconds":1200,"port":8787}`. While behind, one round reads up to 10 consecutive FCH windows of 6 blocks (at most 35 FAPI queries per server) and one BCH window of 3 blocks; BCH stays at one window while Blockchair stands in, because each BCH window repeats the address histories. If a later window fails, the verified windows before it are kept; a conflict stops the round.

With `ELECTRUM_SERVERS=default` (or a comma-separated `host:port` list) in `config/monitor.env`, public Electrum (Fulcrum) servers replace BCHBlockExplorer as the first BCH source, paired with ActorForth; Blockchair stands in only when Electrum is unavailable. The hall connects over TLS with certificate and host checks, tries the listed servers in order, and uses a server only if its block at the BCH fork height 478,559 is BCH's. It reads raw headers, script-hash histories of the watched addresses, raw transactions and Merkle branches, and checks all of them by hashing: each header against ActorForth's block, each history against ActorForth's, each transaction's bytes against its ID and its branch against the header, and each spent coin against its raw parent transaction. CashTokens prefixes are removed from output scripts, as the other providers report them. With Electrum first, an ActorForth outage pauses the round: Blockchair cannot supply the block's transaction list.

With `BCHN_RPC_COOKIE` set in `config/monitor.env` (and optionally `BCHN_RPC_PORT`, default 8332), the hall's own pruned Bitcoin Cash Node replaces BCHBlockExplorer as the first BCH source. The node is read over JSON-RPC on 127.0.0.1 only, with its cookie file, using `getblockchaininfo`, `getblockhash` and `getblock` at verbosity 3. A block outside the prune window, a starting or unreachable node, or a reply over 64 MB counts as an outage, so Blockchair stands in for that round only. A record whose FAPI block label names a replaced block at the same height is accepted when the Merkle root and totals prove it, and counted as `staleLabels` in the round's FCH trace. Choose a port from 1024–65535. The first run starts immediately. There is one writer per directory. After an incomplete read the delay doubles up to 1,800 seconds. The next allowed time survives restarts. `--monitor-once config data` performs one due round with no HTTP listener. An early retry returns the previous sample and STARTING without contacting the providers. Use `--check-monitor config` for local validation without polling.

| State | Meaning |
| --- | --- |
| STARTING | First sample or waiting for a persisted retry time. |
| PROVIDERS_OK | Both provider pairs returned matching tips or agreed on a lower block within two heights. No addresses watched. The dealer feed stays disabled. |
| CURRENT | WATCH covered both common heights in the latest successful round. This describes the supplied providers and cutoffs only. |
| CATCHING_UP | A bounded history window committed. At least one common height is still ahead. |
| PAUSED | An outage, gap over two blocks, quota, unsupported evidence or incomplete scan prevented joint progress. Retry uses backoff. |
| FROZEN | A reorganization that is too deep or touched a payment, a hash conflict that lasted six rounds, or a ledger integrity failure needs operator review. No automatic polling or reset, even on restart. |
| STALE | The last successful sample aged beyond two intervals plus 30 seconds, or the clock moved behind it. The mobile feed is unavailable. |

**Short reorganizations.** After a hash conflict the monitor asks both sources again for the recent blocks. If both name the same replacement for the checkpoint, at most 30 FCH or 10 BCH blocks deep (each chain's own reorganization protection), it drops the replaced blocks from the ledger, notes them in the `rollbacks` table and records the round as PAUSED with the issue `REORGANIZED` and `rolledBack` in that chain's trace. The next round reads the replacement blocks. It does this only when no dropped block holds a movement of a watched address, and none was the cutoff of a round that published an event; otherwise it freezes with the ledger unchanged. While the two sources name different blocks, the round is PAUSED with `HASH_CONFLICT` and retried, and the sixth such round in a row freezes. The lookups that settle a conflict are not in the round's query counts.

Always inspect `state`, `latest`, its timestamps and the two network traces. A running process by itself proves no coverage. Times are Unix seconds except elapsedMs. A reported gap of one or two heights requires the higher peer to agree on the lower height. In PROVIDERS, a higher BCHBlockExplorer tip uses block-index to fetch the hash at the lower height. A higher ActorForth tip uses one or two raw 80-byte headers. SwapHall rehashes each and follows its parent hash back to the lower tip. A higher Blockchair tip uses a bounded block summary at the lower height. Only matching hashes pass. These checks establish provider agreement, without verifying transaction inclusion or chain work. WATCH still checks full blocks, transactions and address histories. FCH checks the exact hash at the lower height. A shared block cannot establish which competing branch has consensus. In PROVIDERS mode the monitor samples tips only and makes no claim of continuous block history. The optional dealer mode supplies history and checks continuity.

## Costs and providers

DOGE is read from two Electrum operators, at most every 180 seconds. `DOGE_ELECTRUM_SERVERS` lists two to four of them. The first two work; a later one takes the place of one that fails or is more than two blocks behind. That one rests for 10 minutes, doubling up to 6 hours, and then returns. Two working operators that disagree pause the round: a backup never settles a disagreement. The same host can't count as two operators, but the hall can't tell whether two hosts belong to one person. Choose operators that are independent.

A connection to an Electrum server is kept between rounds. Each round asks for the newest block, and stops there if it has already read it. Otherwise it asks for the new headers and one hash per watched address, and reads an address's history again only when that hash has changed. `host:port#HASH` accepts only the certificate with that SHA-256 hash, while it is valid; it works in `ELECTRUM_SERVERS` too. To get the hash, run `openssl s_client -connect HOST:PORT </dev/null 2>/dev/null | openssl x509 -noout -fingerprint -sha256`, compare it from a second network, and write it in lower case without colons.

Allow DNS, outbound UDP 8500 with replies for fapi.freecash.org and fapi.cid.cash, and outbound HTTPS for BCHBlockExplorer, ActorForth and backup Blockchair. BCH response deadline is 20 seconds. Initial tips are requested concurrently. One unavailable primary can be replaced by Blockchair. The monitor also recognizes an explicit BCHBlockExplorer inSync=false or bestHeight behind its backend, and ActorForth initialblockdownload=true. Each requires a valid mainnet tip. Wrong network, malformed data, an index ahead of the node, a large gap or contradictory evidence cannot authorize replacement. Equal-height conflicting hashes pause the monitor even when a peer says it is still syncing, and freeze it if they last. Both surviving providers must validate the same cutoff. A second failure pauses or freezes the round.

The normal PROVIDERS round uses one BASE search on each FCH peer and one HTTPS tip request on each BCH primary. At a 180-second interval, 480 normal rounds would mean 960 BASE queries and 960 BCH GETs a day. Actual rates depend on duration and retries. Gaps and address history can cost more. Per-round caps are eight BASE searches per FCH peer, 16 GETs per BCH primary and 12 for Blockchair. Query limits are not spending limits. Check permission and quotas before unattended use. A temporary FUDP identity is used without a wallet or automatic recharge. If public access is unavailable the monitor can pause.

`latest` includes sampled heights and hashes, time, last HTTP status, query counts and provider-reported FAPI charge. `totals` includes paused rounds, hash or ledger conflicts, observed gaps and successful scan time. `providers` contains lifetime sums for this database, and `today`, the requests on the latest UTC day. FCH latency measures BASE queries only. Handshakes and retries at transport level are outside query totals. Reported charges are upstream values, with no assumed exchange rate. The metrics database retains 2,048 recent samples plus totals. The system journal can contain additional older output.

## Provider monitoring reports

Run reports as the same user as the monitor. A new installation includes the report JAR. For the original Ubuntu package, send just the two small files from the Mac, replacing SSH_USER and SERVER with your login and host.

```sh
cd /path/to/SwapHall/target
scp swaphall-report.jar swaphall-report.jar.sha256 SSH_USER@SERVER:swaphall-monitor/
```

For this update run `cd ~/swaphall-monitor && sha256sum -c swaphall-report.jar.sha256` on Ubuntu. Leave the running service and its existing lib directory in place. No restart, credentials, configuration change or API access is needed.

```sh
cd ~/swaphall-monitor
java -jar swaphall-report.jar
java -jar swaphall-report.jar --hours 6
java -jar swaphall-report.jar --day 2026-12-22 --zone Asia/Shanghai
java -jar swaphall-report.jar --json
```

For a private, offline HTML report on the Mac run the following in a Mac terminal. Open the file only if the command succeeds.

```sh
umask 077
ssh SSH_USER@SERVER 'cd ~/swaphall-monitor && java -jar swaphall-report.jar --zone Asia/Shanghai --html' > provider-report.html
```

The default window is the last 24 hours, ending at the current second. `--hours N` accepts 1 to 8760 hours. Alternatively, `--day YYYY-MM-DD` selects a calendar day, from local midnight to the next midnight. UTC is the default zone. Each complete round is attributed to its finish time, including calls from a round spanning midnight. The daily table counts only the part of each day inside the selected window. JSON includes the daily breakdown by provider and Unix timestamps in seconds. `from` is inclusive and `untilExclusive` is exclusive.

The reader uses a single read-only SQLite transaction against data/providers-metrics.db. Use `--watch` to select data/watch-metrics.db, or `--data DIR` to change the parent directory. Keep SQLite side files in place. A missing database, broken sequence or clock inconsistency causes an error. No data in the selected range produces an empty report. The 2,048-round retention limit applies to all windows. Inspect the first and last timestamps and any warnings before comparing periods.

* **Availability** is the percentage of queried rounds with a returned tip, no provider failure and a successful last HTTP status when applicable. A failed FCH bootstrap can prevent either peer from being queried. These zero-query samples appear as skipped. Blockchair is evaluated only when used. A clean response can disagree with its peer.
* **Latency** uses nearest-rank percentiles over clean rounds. Each value sums the query durations for that provider in the round. FCH setup time is excluded. Round latency includes concurrent work and failed rounds. Last HTTP codes count final statuses per sample. Zero means no response status.
* **Agreement** counts accepted pairs separately for FCH and BCH. Exact and verified lag are successful subsets. Conflicts are hash or checkpoint conflicts. The overall disagreement count follows the monitor and counts a round once for any height gap or freeze, including ledger freezes. Lower tip counts apply to the final pair. Backup use means Blockchair was queried. Failures on the replaced provider remain visible.
* **Coverage** reflects recorded attempts. Passed includes WATCH catch-up. A start over 30 seconds past the prior scheduled retry is flagged. The service can be down between recorded attempts. No missing samples are counted as successes or extrapolated into daily totals.
* **Usage** counts recorded calls including failed attempts. FAPI units are the reported charges, without a conversion to coins. Missing charges and unused latency values are shown as a dash in the tables and null in JSON.

### Reading Stage 1 results

The JSON report uses schemaVersion 2. Earlier rounds retain their totals and original errors. Only new records contribute to per-request timing. The operations table includes failed calls, grouped by host and TIP, HEADER, BLOCK, ADDRESS, TRANSACTION or CASH. FAPI setup and transport retries stay outside the query counts. A successful request can still fail the subsequent agreement check. The JSON operations map includes counts by outcome. The bchVerification map lists the final comparison methods used.

The terminal and HTML reports show up to 30 recent abnormal rounds in chronological order. Use --json to read all recorded events within the selected window. Check the operation, outcome, provider, block heights and whether Blockchair was accepted. INDEX_BEHIND_NODE, INDEX_SYNCING and INITIAL_BLOCK_DOWNLOAD identify distinct synchronization conditions. HTTP_429, REQUEST_TIMEOUT and CONNECTION_FAILED identify different availability problems. A previous READ_FAILED_IllegalArgumentException stays unclassified. No provider payloads, request URLs, API keys or exception messages are stored in these details.

## hall.json by hand

`--setup` writes this file. Its fields, if you need to check or prepare one yourself:

- `hallId`, `allowedOwners`, and for each dealer its `sid`, `owner`, `swapHallId`, `revision` (the transaction of its latest publication or update), fees and per-chain limits, as published.
- `start`: a block of each chain, with its hash. The hall reads from the next block on.
- For each chain, the `dealer`, `vault` and `recovery` addresses and their exact balances at `start`, in base units. BCH addresses are lowercase CashAddr without the prefix. A wrong balance makes the hall's reserves wrong.

The ledger belongs to one exact `hall.json`. After any change, the hall refuses the old ledger and needs a new one (see [adding a dealer](UBUNTU.md#add-or-change-a-dealer)). The metrics and the ledger are separate SQLite files. Stop the service before copying the data directory, with its side files.

## Dealer key change

When the owner replaces a lost dealer phone (MySwap `INCIDENTS.md`), the dealer service names a new `dealerPubkey`. The hall follows it only from its configuration, after the old key's sweeps are final:

1. Stop the service and set the old `data/watch.db` (and its `-shm` and `-wal` files) aside.
2. In `config/hall.json`, for each of `fch` and `bch`: move the old `dealer` address and its `openingDealer` into a new `previous` list as `{"dealer": …, "openingDealer": …, "sweptAt": H}`, where `H` is the block height of that chain's sweep. Set `dealer` to the new key's address on that chain and `openingDealer` to its balance at the `start` checkpoint (normally 0). Set `revision` to the dealer update naming the new key. Keep `start`, so the rescan covers the old key's history.
3. Run `java -jar swaphall.jar --check-monitor config`, then `--check-registration` as for any revision, and start the service. It rescans from `start`.

From then on, payments to the old address in blocks before its sweep stay the old key's orders, which the new phone settles with the new key; payments to it from the sweep's block on are listed for review (the owner refunds them by hand). The reserve counts only the new dealer address and the vault. The hall relays only transactions the new key signs.

## Dealer deliveries and FAPI calls

FUDP encrypts every packet between the caller's key and the hall key, and names the caller by its key, so the hall takes a delivery only from a dealer FID in `config/hall.json`. It relays a transaction only after checking it against an order it has observed itself. The monitor refuses to start if the hall key file can be read by others, if only some of the relay settings are present, or if relaying is on without `ELECTRUM_SERVERS`, because BCH is broadcast through those servers only.

| Call | Who | Price |
|---|---|---|
| `swap_hall.health`, `swap_hall.dealers`, `swap_hall.payment` (`network`, `txid`) | anyone | free |
| `swap_hall.history` (`sid`, `after`, `limit`) | anyone | per KB |
| `swap_hall.fees` (`sid`) | anyone | free |
| `swap_hall.status`, `swap_hall.deliver` | the hall's registered dealers | free |

The free reads (`pairs`, `health`, `dealers`, `payment`, `fees`) answer each peer at most 60 times a minute and all peers together at most 600 times, then 429; the dealers' calls are not limited. Priced calls use FAPI's own accounts: a caller tops up by paying the hall's FID, which the server
learns from the pinned upstream `fapi.cid.cash`. The dealer's `swap_hall.status` and `swap_hall.deliver` replace the retired `swaphall.status` and `swaphall.delivery`.

## Hall fees

The hall counts what each dealer owes it under [FBSP2V6](../protocols/FBSP2V6_SwapHall.md#hall-fees), in `data/fees.db` (and `fees-doge.db` or `fees-bch.db`). It collects nothing until both services are updated on chain: the hall's lists FBSP2V6 with `params.feeMinimums`, and the dealer's lists FBSP1V6. There is nothing to configure: the hall reads both services from its two FCH sources about once an hour.

- **See the debts:** `swap_hall.fees` with the dealer's `sid`, or on the server `curl http://127.0.0.1:PORT/dealers/SID/fees`. `complete` is `false` while something could not be read.
- **An overdue dealer** is left out of `swap_hall.dealers` and `swap_hall.pairs`, unless the caller adds `all: true` (on the server, `/dealers?all=true`). Its payouts, refunds and payment lookups go on as before.
- **Only time in which the hall served the pair counts** towards the three days a dealer has. If a source fails or the two differ, no dealer becomes overdue. After a freeze, three more days are left out, because a dealer may still be settling a loss from the reorganization when the hall reads on. Keep `fees.db` when you clear a freeze: it remembers both.
- **Fee payments** come in through `swap_hall.deliver` and are written to `data/relays.jsonl` with the action `FEE` or `OWNERFEE`. They are not credited as the dealer's balance for priced calls.
- **Keep `fees.db` in your backups.** If it is lost, the hall reads the rest again, but the three days start again, and a DOGE swap whose payment was mined under another ID is no longer counted.

The hall only receives here. What it may spend is the next section, and off by default.

## The hall's own payments

Callers' top-ups and hall fees arrive at the hall key's address. By default they stay there, and you move them with a wallet. With `config/payments.json` the hall can make two kinds of payment by itself, and no other ([FBSP2V6](../protocols/FBSP2V6_SwapHall.md#the-halls-own-money)):

```json
{
  "fapi": ["fapi.freecash.org", "fapi.cid.cash"],
  "owner": {
    "FCH": {"from": "10", "keep": "1"},
    "DOGE": {"from": "1", "keep": "0"}
  }
}
```

- **`fapi`** lists the FCH servers the hall may pay. It then scans the chain under its own key. When its credit at one of them falls below 1% of that server's published minimum payment, it pays that minimum: at most 0.1 FCH, at most once a day for each server, only to its pinned address, and not again until the server has credited it, or for a week.
- **`owner`** sets, for each coin of your pairs, from which balance on the hall pays you, and how much it keeps. Amounts are in coins, written as text. There is no address to set: the hall pays the owner its service has on chain, as both FCH sources report it, and only while the service still names this key.
- Leave either part out to switch it off. Delete the file to switch off both. Restart the hall after a change.

It needs the options of [step 6](UBUNTU.md#6-set-the-options): the hall key and its dealer connection, and `ELECTRUM_SERVERS` to pay in BCH.

- **One payment at a time,** saved before it is sent. Only the same bytes are sent again, until the payment is 30 FCH, 10 BCH or 120 DOGE blocks deep. Only coins that deep are spent.
- **Relaying never depends on it.** Payouts go out under a temporary key. If the hall's credit is used up and it has no money, one round can fail; then it scans under a temporary key again.
- **See it** on the server with `curl http://127.0.0.1:8787/payments`: balances and credit in the smallest units, the payment on its way, and `problems`, which are also in the journal. Every payment is a line in `data/payments.jsonl`.
- **Don't spend from the hall key with a wallet while this is on.** The hall waits until your transaction is final and then reports it as a stranger's.
- **Keep `data/payments-FID.json`** when you move the hall or reset its records. It may hold a payment already sent. If it can't be read, the hall doesn't start: preserve it for review.
- **The risk:** the key that holds this money is on an online server. Low thresholds keep small what a thief could take. After you publish a new hall key, the hall no longer moves what is left at the old one: move it with a wallet.

## User service problems

### "No native library found" or an unreadable journal

SQLite runs its library from Java's temporary directory. If the server's `/tmp` is mounted `noexec`, that fails. The service uses `~/swaphall-monitor/tmp` instead. For commands you run yourself, such as the reports, add `-Djava.io.tmpdir="$HOME/swaphall-monitor/tmp"` before `-jar`.

### "Start request repeated too quickly"

The service allows four starts in ten minutes, to stop a crash loop. After several restarts of your own, run `systemctl --user reset-failed swaphall-monitor`, then start it again.

### Permission denied under /run/user/0

This path belongs to root. An account switch can leave a stale user session. Log in directly as the intended service user over SSH. Leave the permissions under /run/user alone. The installer selects the effective UID's runtime directory and checks the user manager before installing the unit.

For an older installer or an existing shell, run the following as the service user. These changes affect the current shell only.

```sh
export XDG_RUNTIME_DIR="/run/user/$(id -u)"
unset DBUS_SESSION_BUS_ADDRESS SYSTEMD_BUS_ADDRESS
if [ -S "$XDG_RUNTIME_DIR/bus" ]; then
    export DBUS_SESSION_BUS_ADDRESS="unix:path=$XDG_RUNTIME_DIR/bus"
fi
cd "$HOME/swaphall-monitor" &&
systemctl --user show --property=Version &&
sh install-user.sh
```

If the user manager is unavailable, check `systemctl status "user@$(id -u).service" --no-pager`. On a systemd host, an administrator can start an inactive manager with `sudo systemctl start "user@$(id -u).service"`. Retry the block above. See [systemd user services](https://man7.org/linux/man-pages/man5/user@.service.5.html).
