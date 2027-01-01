# Run your own SwapHall on Ubuntu

A hall watches the FCH and BCH chains, and DOGE if you add it, for the swap dealers you admit. It shows wallets their reserves, orders and payments, and relays the payouts the dealers sign. It never holds customer money and never signs a payout. It can pay its own costs and its owner from the money it earns, if you switch that on.

These steps take you from an empty server to a serving hall. Commands with `sudo` need an administrator; run everything else as one ordinary user. Never run the hall as root.

## Before you start

| You need | Why |
|---|---|
| Ubuntu 24.04, 1 GB of free memory, 5 GB of disk | The hall reads public servers and stores no blockchain |
| A fixed public address and one inbound UDP port (8600 here) | Wallets and dealers connect to it |
| An owner key with a little FCH, in your own wallet | It publishes the hall on chain. It never goes on the server |
| At least one dealer who wants to use your hall | A hall with no dealer has nothing to watch |
| `swaphall-monitor.tar.gz` and its `.sha256` | The hall, with all its libraries, from the [releases page](https://github.com/nobodyoffc/SwapHall/releases) |

The hall needs outbound UDP 8500 (the FCH servers), and outbound TCP 443 and 50002 (the BCH sources).

## 1. Install the package

```sh
sudo apt update && sudo apt install -y openjdk-17-jre-headless curl
java -version          # must say 17 or later
```

Copy both files to the server's home directory, then:

```sh
cd "$HOME" && umask 077
sha256sum -c swaphall-monitor.tar.gz.sha256 && tar -xkzf swaphall-monitor.tar.gz
cd "$HOME/swaphall-monitor" && mkdir -p config
```

The checksum only shows that the copy is complete. Compare it with the one its publisher shows you in another place.

## 2. Create the hall key

```sh
java -jar swaphall.jar --new-hall-key config/hall.key
```

This prints the hall's `dealer` (its FID) and `dealerPubkey`. The private key stays in the file, readable only by you.

- **Back the file up offline.** Whoever has it can pose as your hall. Without it you must publish a new key.
- Payments for priced calls go to this FID. Move them out from time to time, or let the hall do it: see [the hall's own payments](REFERENCE.md#the-halls-own-payments), off by default.
- Use a new key. Never use your owner key or a dealer's key here.

## 3. Publish the hall

With your **owner key**, put this FEIP5 record on the Freecash chain, in one line, as you publish any FEIP5 service. Replace every value in capitals:

```json
{"type":"FEIP","sn":"5","ver":"3","name":"Service","data":{"op":"publish","stdName":"YOUR HALL NAME","type":"FAPI@No1_NrC7","components":["SWAP_HALL@No1_NrC7"],"dealer":"DEALER FROM STEP 2","dealerPubkey":"DEALERPUBKEY FROM STEP 2","home":{"api":"fudp://YOUR.SERVER.ADDRESS:8600"},"pricePerKB":"0.00001","params":{"protocolDids":["c2c5c98e1b979d526e0fd4cbcd0d8af13e43c4fde8f4f88f96cf35469e0b8a05","556ee1b94fcbedc3d1f9d11be34ced529710f8987f2eafc19707c07e3426982d"],"feeDestinations":{"FCH":"YOUR FCH ADDRESS","BCH":"bitcoincash:YOUR BCH ADDRESS"}}}}
```

The transaction's ID is your hall's **SID**. The two `protocolDids` are [the hall protocol](https://github.com/nobodyoffc/SwapHall/tree/claude/plan-phase0/protocols), FBSP2V4 and FBSP2V3. `pricePerKB` is your price for the one priced call, in FCH; the calls a swap needs are free.

## 4. Have your dealers join

Each dealer's owner updates their dealer service on chain so that both `services` and `params.swapHallId` hold your hall's SID. They send you their dealer SID. The service must be active, follow FBSP1V3, and its dealer key must have declared the owner as its master.

Admit only dealers you are willing to list: your hall shows them to its users.

## 5. Prepare the configuration

```sh
java -jar swaphall.jar --setup config HALL_SID DEALER_SID
```

For several dealers, separate their SIDs with commas, without spaces. It takes about half a minute. It reads your hall's and the dealers' published records, picks a starting block of each chain, and works out the dealers' balances there. Two independent sources must agree on everything, or it writes nothing and says why. Then it prints the result:

- Check that it says `matches hall.key` and shows your address.
- Compare the balances with a block explorer. They are as of the starting block, 30 FCH and 10 BCH blocks ago.

**Orders open at the start:** the hall knows only payments made after its starting blocks, so it can't relay a payout for an earlier one. Run this when the dealer has no open order. Or add an earlier FCH and BCH height at the end of the command, before the oldest open payment; the hall then needs longer to catch up.

## 6. Set the options

```sh
cat > config/monitor.env <<EOF
ELECTRUM_SERVERS=default
SWAPHALL_RELAY=on
SWAPHALL_FUDP_PORT=8600
SWAPHALL_HALL_KEY_FILE=$HOME/swaphall-monitor/config/hall.key
SWAPHALL_FAPI_PRICE_PER_KB=0.00001
EOF
chmod 600 config/monitor.env
```

Use the port and price you published. `ELECTRUM_SERVERS=default` reads and sends BCH through public Electrum servers. A `BLOCKCHAIR_API_KEY=` line is optional: Blockchair then stands in when a BCH source fails.

## 7. Open the port

```sh
sudo ufw allow 8600/udp        # if the server uses ufw
```

Open inbound UDP 8600 in your hosting provider's firewall or security group too. Never open port 8787: it is the hall's local status page.

## 8. Start the hall

```sh
sh install-user.sh
sudo loginctl enable-linger "$(id -un)"
```

The installer checks the files and the configuration, then starts the hall as a service of your user. The second command keeps it running after you log out and starts it at boot.

## 9. Check it

On the server:

```sh
curl -fsS http://127.0.0.1:8787/monitor | python3 -m json.tool | head -20
```

`state` is `CATCHING_UP` at first and `CURRENT` once the hall has read up to the present, normally within an hour. Then, **from another computer** with the package unpacked:

```sh
java -jar swaphall.jar --check-hall HALL_SID
```

`OK` means the hall answers at its published address under its published key and is current. `NOT REACHED` is usually a closed port. `REACHED, NOT SERVING` means it is still catching up, or paused. Then ask a dealer to check the hall link in their app, and try one small swap.

## Day to day

```sh
systemctl --user status swaphall-monitor --no-pager
journalctl --user -u swaphall-monitor -n 20 --no-pager
systemctl --user restart swaphall-monitor
```

| State | What to do |
|---|---|
| `CURRENT`, `CATCHING_UP` | Nothing |
| `PAUSED`, `STALE` | A source failed or lags. The hall retries by itself. If it lasts for hours, look at `latest` in `/monitor` |
| `FROZEN` | The hall found something it must not settle by itself, such as a reorganization that touched a payment. Follow the steps below |

### Clear a freeze

Never delete the data directory to clear a freeze. First find out what happened, comparing the last blocks and payments with two explorers. Then keep the old record and start a new one:

```sh
cd "$HOME/swaphall-monitor" && systemctl --user stop swaphall-monitor
old=data-frozen-$(date +%F-%H%M) && mkdir "$old" && mv data/watch* "$old"/
systemctl --user start swaphall-monitor
```

The hall reads again from its starting blocks and refuses relays until it is current. `data/fapi` (your callers' credit), `data/fees*.db` (for how long dealers have owed their fees) and `data/relays.jsonl` stay in place.

### Add or change a dealer

The ledger belongs to one exact configuration, so a new one starts with a new record. Do this when no dealer has an open order. While the hall catches up, it relays nothing.

```sh
cd "$HOME/swaphall-monitor" && systemctl --user stop swaphall-monitor
old=before-$(date +%F-%H%M) && mkdir "$old" && mv data/watch* config/hall.json "$old"/
java -jar swaphall.jar --setup config HALL_SID ALL_DEALER_SIDS
systemctl --user start swaphall-monitor
```

Name every dealer the hall should serve, not only the new one. Do the same when a dealer changes its fees or limits. The hall's payment history then starts at the new blocks; the old record stays in the folder. A dealer that replaced its **key** needs [another procedure](REFERENCE.md#dealer-key-change).

### Serve FCH/DOGE too

One hall can serve FCH/DOGE beside FCH/BCH, under the same key and address. Each pair keeps its own record, so a frozen pair doesn't stop the other. The dealer's service must name FBSP1V5.

1. Allow outbound TCP 50022 and 50002: the two DOGE operators. To use others, or your own server, set `DOGE_ELECTRUM_SERVERS=host:port;host:port` in `config/monitor.env`, with a semicolon between operators. A third and a fourth are backups. For a server that signs its own certificate, add the certificate's SHA-256 hash: `host:port#HASH`. See the [reference](REFERENCE.md#costs-and-providers).
2. Prepare it: `java -jar swaphall.jar --setup config HALL_SID DOGE_DEALER_SID`. It writes `config/hall-doge.json` and leaves `hall.json` alone. The balances shown are 30 FCH and 120 DOGE blocks old. If the dealer publishes start heights, the record begins there at the latest, and payments up to them count as its owner's funding.
3. If `config/monitor.env` has a `SWAPHALL_DEALER_TOKEN` from an older version, add `SWAPHALL_DEALER_SID` with the SID of the dealer it belongs to. Otherwise the hall doesn't start with a second dealer.
4. Restart the hall, and check both pairs in its log.
5. Then publish an update of your hall's service that adds the ID of [FBSP2V5](../protocols/README.md) to `protocolDids`, and `"pairs":["FCH/BCH","FCH/DOGE"]` to `params`. Send the whole record: an update replaces it.

If one DOGE operator is down, the pair waits until it is back.

### Update the hall

The [releases page](https://github.com/nobodyoffc/SwapHall/releases) also has a small `swaphall-stage1.tar.gz` and its `.sha256`. It replaces the application, keeps your configuration and data, and goes back by itself if the new version does not start:

```sh
cd "$HOME" && umask 077 && sha256sum -c swaphall-stage1.tar.gz.sha256
update=$(mktemp -d "$HOME/swaphall-update.XXXXXXXX") && tar -xzf swaphall-stage1.tar.gz -C "$update"
cd "$update/swaphall-stage1" && python3 -B update.py --check && python3 -B update.py
```

To go back later, run `python3 -B update.py --rollback DIRECTORY` there, with the `saved-jars-` directory it printed.

### Move to another server

Two halls must never run with the same key. Stop the old one first (`systemctl --user disable --now swaphall-monitor`), copy the whole `swaphall-monitor` directory, correct the key's path in `config/monitor.env` if the user name differs, and run step 8. If the address changes, publish an FEIP5 update of your hall with the new `home.api`.

## More

[The reference](REFERENCE.md) covers the settings, states, data sources and their limits, monitoring reports, and problems with the user service.
