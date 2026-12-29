# SwapHall continuous FCH/BCH monitoring on Ubuntu

Use the regular Ubuntu login account that owns the files. No wallet, recovery phrase, signing key or on-chain registration is needed to compare providers. The monitor makes real public queries and writes local SQLite observations. Trading, payment hints, uploads, signing, recharge and relay are disabled. The listener accepts GET only on IPv4 loopback. Do not make port 8787 public.

## Upgrade a running monitor to Stage 1

Keep the existing service, config, libraries and SQLite history. Only the two application JARs and their entries in SHA256SUMS change. The updater briefly restarts the user service. The current round can be interrupted. The last committed observations and retry time are retained. No signing, trading or automatic recharge is enabled.

The development build produces a small swaphall-stage1.tar.gz and a matching .sha256 next to the full archive. On the Mac, from the package directory, substitute your own SSH login and host.

```sh
scp swaphall-stage1.tar.gz swaphall-stage1.tar.gz.sha256 SSH_USER@SERVER:
```

On Ubuntu log in as the ordinary owner of ~/swaphall-monitor. Keep the current monitor running. Run these commands without sudo. Compare the checksum with the Mac copy. The private temporary directory keeps the update separate from earlier extractions.

```sh
cd "$HOME" &&
umask 077 &&
sha256sum -c swaphall-stage1.tar.gz.sha256 &&
update_dir=$(mktemp -d "$HOME/swaphall-update.XXXXXXXX") &&
tar -xzf swaphall-stage1.tar.gz -C "$update_dir" &&
cd "$update_dir/swaphall-stage1" &&
python3 -B update.py --check &&
python3 -B update.py
```

The check verifies the package, installed runtime libraries, service directory and settings. The update also carries any `-SNAPSHOT` library, currently FC-JDK, because its version number does not change when it is rebuilt. Every other library must already match the release. `BUILD.json` records the SwapHall and Freeverse commits and the FC-JDK checksum, and the saved directory keeps the previous copies for rollback. It reads the existing journal when present. A fresh /monitor response must have diagnosticsVersion 2, readOnly true, tradingEnabled false and the configured mode. STARTING can last until the persisted retry time. A PAUSED or FROZEN state is a monitoring result and will be preserved. A successful software restart says nothing about provider agreement.

```sh
curl -fsS http://127.0.0.1:8787/monitor | python3 -m json.tool
java -jar "$HOME/swaphall-monitor/swaphall-report.jar" --data "$HOME/swaphall-monitor/data" --zone Asia/Shanghai
```

Use the configured port if different, and add --watch for WATCH reports. Keep the extracted update directory. If the new process cannot start or its endpoint fails the check, the updater attempts to restore the saved files and restart the earlier application. To revert later run `python3 -B update.py --rollback /path/to/saved-jars-directory` in that update directory, using the exact saved directory printed during installation. Rollback leaves all journal and configuration files in place. Never clear a freeze by deleting the data directory.

## First install

From the development Mac, replace SSH_USER and SERVER with your Ubuntu login and host. Run `mvn package` and `python3 -B deploy/package.py` from the SwapHall checkout first. The package includes the Java application and its runtime dependencies.

```sh
cd /path/to/SwapHall/target
scp swaphall-monitor.tar.gz swaphall-monitor.tar.gz.sha256 SSH_USER@SERVER:
ssh SSH_USER@SERVER
```

On Ubuntu use a normal SSH login with the user systemd manager available. Check Java 17 and curl, already used for the trial. Stop an old demonstration listener on the same port or set a different port in config/monitor.json. Existing trial databases are separate.

```sh
cd "$HOME"
umask 077
/usr/bin/java -version
sha256sum -c swaphall-monitor.tar.gz.sha256 && tar -xkzf swaphall-monitor.tar.gz
cd "$HOME/swaphall-monitor"
sh install-user.sh
sudo loginctl enable-linger "$(id -un)"
```

Stop if a command fails. Compare the digest with the local Mac copy. Do not use sudo for extraction or installation. The installer checks packaged files, creates a private default configuration if absent, validates the monitor configuration and systemd unit, then enables and starts a user service. [User lingering](https://man7.org/linux/man-pages/man1/loginctl.1.html) keeps that user's service manager running after logout and starts it at boot. This is a user-wide setting. Only the loginctl command may need administrator access. Do not change lingering if an existing server policy already manages the account's lifetime.

If user systemd is unavailable, check `systemctl --user status` from a normal SSH session. To run in the foreground without installing a service, copy examples/monitor.json to config/monitor.json in a fresh private config directory and use `java -jar swaphall.jar --monitor config data`. Never run the foreground command while the service owns that directory.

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

## Operation

```sh
systemctl --user status swaphall-monitor --no-pager
curl -fsS http://127.0.0.1:8787/monitor | python3 -m json.tool
journalctl --user -u swaphall-monitor -n 20 --no-pager
systemctl --user restart swaphall-monitor
systemctl --user stop swaphall-monitor
systemctl --user start swaphall-monitor
```

To disable automatic start and stop the process use `systemctl --user disable --now swaphall-monitor`. Keep the data directory. For remote viewing, use an SSH tunnel from the Mac, for example `ssh -N -L 127.0.0.1:8787:127.0.0.1:8787 SSH_USER@SERVER`. Use the same loopback URL. The service has no TLS or public authentication layer.

The editable config is `~/swaphall-monitor/config/monitor.json`. A new installation uses

```json
{"mode":"PROVIDERS","intervalSeconds":180,"port":8787}
```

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

Allow DNS, outbound UDP 8500 with replies for fapi.freecash.org and fapi.cid.cash, and outbound HTTPS for BCHBlockExplorer, ActorForth and backup Blockchair. BCH response deadline is 20 seconds. Initial tips are requested concurrently. One unavailable primary can be replaced by Blockchair. The monitor also recognizes an explicit BCHBlockExplorer inSync=false or bestHeight behind its backend, and ActorForth initialblockdownload=true. Each requires a valid mainnet tip. Wrong network, malformed data, an index ahead of the node, a large gap or contradictory evidence cannot authorize replacement. Equal-height conflicting hashes pause the monitor even when a peer says it is still syncing, and freeze it if they last. Both surviving providers must validate the same cutoff. A second failure pauses or freezes the round.

The normal PROVIDERS round uses one BASE search on each FCH peer and one HTTPS tip request on each BCH primary. At a 180-second interval, 480 normal rounds would mean 960 BASE queries and 960 BCH GETs a day. Actual rates depend on duration and retries. Gaps and address history can cost more. Per-round caps are eight BASE searches per FCH peer, 16 GETs per BCH primary and 12 for Blockchair. Query limits are not spending limits. Check permission and quotas before unattended use. A temporary FUDP identity is used without a wallet or automatic recharge. If public access is unavailable the monitor can pause.

`latest` includes sampled heights and hashes, time, last HTTP status, query counts and provider-reported FAPI charge. `totals` includes paused rounds, hash or ledger conflicts, observed gaps and successful scan time. `providers` contains lifetime sums for this database. FCH latency measures BASE queries only. Handshakes and retries at transport level are outside query totals. Reported charges are upstream values, with no assumed exchange rate. The metrics database retains 2,048 recent samples plus totals. The system journal can contain additional older output.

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

## Switch to dealer observation

Stop the service. Keep provider metrics under data/providers-metrics.db. Prepare config/hall.json using examples/hall.json only as a schema. Its fictional addresses cannot be used for real observations. Use only public data suitable for disclosure to providers.

1. Pin the hall SID, allowed owner, dealer SID, revision and fees. The trial accepts a fixed revision. It cannot prove historical registration or enforce later service changes.
2. Supply matching FCH FIDs and lowercase BCH P2PKH CashAddr strings without the bitcoincash prefix for dealer, vault and Recovery. The three roles are distinct. A dealer history request can disclose watched public addresses to upstream providers.
3. Pin both opening heights and hashes just before the monitored window. Verify all six balances in integer base units at those blocks. Configure confirmation depths and fixed refund fees. Never guess the opening balances.
4. Change mode to WATCH in config/monitor.json. Run `java -jar swaphall.jar --check-monitor config` and then `systemctl --user start swaphall-monitor`. The first WATCH round creates a separate watch.db and watch-metrics.db.
5. Check /monitor. Each cycle verifies up to six new FCH and three new BCH blocks. The ledger commits both chains together. An unchanged common hash reuses the saved checkpoint. Read /health and /dealers only when serving is true. The monitor publishes a compatible HISTORICAL snapshot with continuous=true. History, payment and dealer feed requests use the same endpoints as the trial. Responses are observations, with no authority to release funds. No dealer feed token is configured by default.

If needed, supply an independent random local SWAPHALL_DEALER_TOKEN for the dealer feed and SWAPHALL_DEALER_SID for multiple dealers, or BLOCKCHAIR_API_KEY for backup access, through config/monitor.env with mode 600. Use systemd environment-file syntax. Never include a wallet private key. No credentials are bundled.

The ledger and telemetry are separate SQLite transactions. A process failure can lose a metric after a durable ledger commit. The ledger remains authoritative for the next scan. Stop the service before copying the entire data directory including any SQLite side files. Preserve a frozen directory, compare both histories and old commitments, and use a separately reviewed opening checkpoint and separate state directory for any new trial. Never delete the ledger to clear a conflict. A change to the fixed hall configuration also requires separate reviewed state. No actual signing, economic settlement, push delivery or repair of a reorganization that touched a payment is implemented here.

## A dealer key change

When the owner replaces a lost dealer phone (MySwap `INCIDENTS.md`), the dealer service names a new `dealerPubkey`. The hall follows it only from its configuration, after the old key's sweeps are final:

1. Stop the service and set the old `data/watch.db` (and its `-shm` and `-wal` files) aside.
2. In `config/hall.json`, for each of `fch` and `bch`: move the old `dealer` address and its `openingDealer` into a new `previous` list as `{"dealer": …, "openingDealer": …, "sweptAt": H}`, where `H` is the block height of that chain's sweep. Set `dealer` to the new key's address on that chain and `openingDealer` to its balance at the `start` checkpoint (normally 0). Set `revision` to the dealer update naming the new key. Keep `start`, so the rescan covers the old key's history.
3. Run `java -jar swaphall.jar --check-monitor config`, then `--check-registration` as for any revision, and start the service. It rescans from `start`.

From then on, payments to the old address in blocks before its sweep stay the old key's orders, which the new phone settles with the new key; payments to it from the sweep's block on are listed for review (the owner refunds them by hand). The reserve counts only the new dealer address and the vault. The hall relays only transactions the new key signs.

## Dealer deliveries over FUDP

A dealer phone sends its signed settlements to the hall over FUDP instead of the loopback HTTP relay. FUDP encrypts every packet between the dealer's key and the hall key, and names the sender by the FID of its key, so the hall takes a delivery only from a dealer FID in `config/hall.json` (`fch.dealer`, which the registration check confirms against the on-chain service). The delivery then goes through the same check as `POST /dealer/deliveries`. No token, certificate or tunnel is needed.

1. Put the hall key on the server yourself, never through a chat or a repository: one line of 64 lowercase hex digits in `~/swaphall-monitor/config/hall.key`, then `chmod 600 config/hall.key`. The hall key holds no funds; it only identifies the hall. Its FID must be the `dealer` of the published hall service.
2. Add to `config/monitor.env`:
   ```
   SWAPHALL_RELAY=on
   SWAPHALL_FUDP_PORT=8600
   SWAPHALL_HALL_KEY_FILE=/home/armx/swaphall-monitor/config/hall.key
   ```
3. Open UDP 8600 inbound, in the server's firewall (`sudo ufw allow 8600/udp`) and in the provider's security group if there is one.
4. Restart the service. Its log prints `FUDP deliveries for <hall FID> on UDP port 8600`; check that the FID is the hall service's `dealer`.

The monitor refuses to start if the key file can be read by its group or others, or if only some of these settings are present.

## The hall as a FAPI server

With `SWAPHALL_FAPI_PRICE_PER_KB` set in `config/monitor.env` (in FCH per KB, for example
`0.00001`), the FUDP node on `SWAPHALL_FUDP_PORT` becomes a light FAPI server with the hall key,
running the `SWAP_HALL@No1_NrC7` component. It needs FC-JDK with external components (Freeverse branch
`claude/fapi-external-components`).

| Call | Who | Price |
|---|---|---|
| `swap_hall.health`, `swap_hall.dealers`, `swap_hall.payment` (`network`, `txid`) | anyone | free |
| `swap_hall.history` (`sid`, `after`, `limit`) | anyone | per KB |
| `swap_hall.status`, `swap_hall.deliver` | the hall's registered dealers | free |

The free reads (`health`, `dealers`, `payment`) answer each peer at most 60 times a minute and all peers together at most 600 times, then 429; the dealers' calls are not limited. Priced calls use FAPI's own accounts: a caller tops up by paying the hall's FID, which the server
learns from the pinned upstream `fapi.cid.cash`. The dealer phone's `swaphall.delivery` and
`swaphall.status` services keep working on the same port. Wallets find the hall as a FAPI service
only once its publication declares one (FBSP2V4, not yet published).
