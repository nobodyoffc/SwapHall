# FBSP2V6_SwapHall

## Contents

[Summary](#summary) · [Specification](#specification) · [Example](#example) · [Security considerations](#security-considerations) · [Versioning](#versioning)

## Summary

| Field | Value |
|---|---|
| Title | SwapHall |
|Type|FBSP|
|SN|2|
|Ver|6|
|Category|API|
|Status|Draft|
|Author||
|Created|2027-01-01|
|PID||

Approved by the owner on 2027-01-01. It adds [hall fees](#hall-fees): the minimum a hall publishes, how it checks what its dealers pay, and the relay of those payments. A call written for [FBSP2V5](FBSP2V5_SwapHall.md) still works. Its answer leaves out only dealers whose fee is overdue.

## Abstract

SwapHall is a FAPI service. It hosts the `SWAP_HALL@No1_NrC7` component on FUDP, the same way FAPI servers host BASE or DISK. Wallets find it on chain and read dealers, terms, payments and history with the FAPI clients they already have. Dealers send their signed deliveries to it under their own keys. Priced reads use FAPI's own accounts.

## Motivation

[FBSP2V3](FBSP2V3_SwapHall.md) proposed an HTTP interface. A public HTTP interface needs a domain, TLS certificates and dealer tokens, and it gives wallets a second kind of API to trust beside FAPI. FUDP already authenticates both peers by their keys. FAPI already defines discovery (FAPI5V1_ServiceDiscovery), request and response formats (FAPI1V1_CoreProtocol) and per-KB charging (FAPI4V1_Economics). Making the hall a FAPI service reuses all of them.

## Specification

The publication, calls and dealer connections below are those of [FBSP2V5](FBSP2V5_SwapHall.md), with the additions for hall fees. Everything in [FBSP2V3](FBSP2V3_SwapHall.md) applies, except its [registration and connections](FBSP2V3_SwapHall.md#registration-and-connections), its [proposed HTTP interface](FBSP2V3_SwapHall.md#proposed-http-interface) and its [economics](FBSP2V3_SwapHall.md#economics). This version replaces those three parts with the sections below. Scanning, verification, history and the relay checks apply to each pair, with the additions in [pairs](#pairs), [relaying DOGE](#relaying-doge) and [relaying a fee payment](#relaying-a-fee-payment).

### Pairs

A hall serves one or more pairs: `FCH/BCH` and `FCH/DOGE`. One service, one key and one account cover them all.

- **Separate records.** Each pair has its own scan, history, reserves and coverage. A pair that pauses or freezes doesn't stop another.
- **Dealers.** A dealer belongs to the pair in its published `params.pair`, and its keys are used in no other pair.
- **DOGE sources.** The hall reads DOGE from two independent operators. Headers and address histories must be the same from both. Each transaction's bytes must hash to its ID, and a Merkle proof must place it in its block. If they differ, or one doesn't answer, the pair waits.
- **Short reorganizations.** The hall may follow one without its operator when both sources agree and no recorded payment is affected: up to 30 blocks on FCH, 10 on BCH and 120 on DOGE. Otherwise the pair freezes for review.

### Publication

The hall owner publishes an FEIP5 service with these fields:

| Field | Value |
|---|---|
| `type` | `FAPI@No1_NrC7` |
| `components` | `["SWAP_HALL@No1_NrC7"]` |
| `home.api` | The FUDP endpoint, `fudp://host:port` |
| `dealer`, `dealerPubkey` | The hall's operating FID and its public key. The hall's FUDP node runs under this key, and callers' top-ups and hall fees are paid to it. |
| `pricePerKB` | The price of priced calls, in FCH per KB, as in FAPI4. Optional: without it every call is free. |
| `params.protocolDids` | Includes this document's DID |
| `params.pairs` | The pairs it serves, such as `["FCH/BCH","FCH/DOGE"]`. Optional: without it, FCH/BCH only. |
| `params.feeMinimums` | The smallest hall fee payment for each asset. Optional. See [hall fees](#hall-fees). |
| `params.feeDestinations` | Used only by dealers under earlier versions. Hall fees under this version go to `dealer`. |

A hall published under FBSP2V3 moves to this version by an FEIP5 update of its existing SID. Dealers name their hall by that SID in `params.swapHallId`, so the update keeps every registration valid.

A wallet finds halls by searching active services of type `FAPI@No1_NrC7` whose `components` include `SWAP_HALL@No1_NrC7`. Alternatively, it starts from a dealer's `params.swapHallId`. Before using a hall, the wallet:

- connects to `home.api`;
- requires the FUDP peer to be the published `dealer`, with the published `dealerPubkey`;
- resolves `params.protocolDids` by the [SwapDealer resolution rules](FBSP1V6_SwapDealer.md#resolving-the-protocol).

The hall is itself a FAPI client for FCH and FEIP. It reads the chain from pinned upstream FAPI servers, and pays for that service itself. For other assets it uses the relevant providers. It keeps its service identity and balances separate from those of its upstreams.

### Calls

All calls use FAPI1 requests and responses over FUDP. A call's parameters are a JSON object, and a successful response carries its result as `data`. Whole numbers are JSON integers, in base units.

| Call | Parameters | Who | Price | Result |
|---|---|---|---|---|
| `swap_hall.pairs` | optional `all` | anyone | free | For each pair: its name, whether it is serving, and the SIDs of its dealers |
| `swap_hall.health` | optional `pair` | anyone | free | Coverage, the last scanned block of each chain, and whether the hall is serving |
| `swap_hall.dealers` | optional `pair`, optional `all` | anyone | free | For each registered dealer of the pair: the service and revision in effect, pair addresses, fees, `feeRate`, `minOutput`, confirmations, exposure limit, public reserves with their dealer and vault parts, availability, and the scan status they come from |
| `swap_hall.payment` | `network` (`FCH`, `BCH` or `DOGE`), `txid`, optional `pair` | anyone | free | Each credit of that transaction to a dealer: order ID, kind, amount, position, revision, decision, settlement transaction and status, as FBSP2V3's `GET /payments/{network}/{txid}` |
| `swap_hall.history` | `sid`, optional `after` and `limit` | anyone | `pricePerKB` | One page of a dealer's public history, with its scan rounds, as FBSP2V3's `GET /dealers/{sid}/history` |
| `swap_hall.fees` | `sid` | anyone | free | For each asset of that dealer: the hall fee earned, payable and paid, the minimum that counts, the [state](#hall-fees), the due time, the next number, the last payment's transaction ID, and the scan status it comes from |
| `swap_hall.status` | none | the hall's registered dealers | free | The caller's dealer SID and pair, the hall's FID, and whether that pair is serving |
| `swap_hall.deliver` | the delivery record | the hall's registered dealers | free | The relay outcome |

`all` is `true` to include dealers whose hall fee is overdue, each with `"feeOverdue": true`. `pair` is a name such as `FCH/DOGE`. Without it, a call means FCH/BCH if the hall serves it, and otherwise the hall's first pair. A payment on BCH or DOGE already names its pair. An FCH payment to an FCH/DOGE dealer needs `pair`. A pair the hall doesn't serve gives code 400. `swap_hall.history`, `swap_hall.status` and `swap_hall.deliver` need no `pair`, because the dealer decides it.

A customer's own lookup is free, so a payment can be checked without an account at the hall. Priced calls use FAPI4's accounts. The caller tops up by paying the hall's `dealer` FID, and the hall's credit allowance applies. Fees for priced calls belong to the hall owner. A swap never requires a priced call.

Errors use FAPI codes:

| Code | Meaning |
|---|---|
| 400 | Malformed parameters |
| 402 | A priced call without enough balance |
| 403 | A dealer call from a key that is not a registered dealer of this hall |
| 404 | An unknown dealer or operation |
| 503 | The hall is not serving, for example while both chains of the pair are not yet current |
| 500 | The call failed inside the hall |

A refused or failed `swap_hall.deliver` is not a relay. A 500, or no answer, leaves the outcome unknown.

### Dealer connections

A dealer is identified by the FUDP key it connects with. The hall accepts dealer calls only from the `dealer` FID of a SwapDealer service registered with it under [FBSP2V3](FBSP2V3_SwapHall.md#registration-and-availability-of-dealers). There are no tokens or sessions to manage. A change of dealer key takes effect with the dealer's FEIP5 update.

`swap_hall.deliver` takes the same signed delivery record as FBSP2V3's `POST /dealer/deliveries`. The hall applies the same checks before relaying. It is idempotent: the same record gives the same outcome, and the hall never asks for another signature. The dealer saves the record before sending it. On an unknown outcome, it sends the same record again until the hall answers.

### Relaying DOGE

The relay checks of FBSP2V3 apply, with DOGE's `minOutput` and signature form: ECDSA with the hash type `ALL` (0x01) and no fork flag. Deliveries on FCH and BCH keep the fork flag (0x41). The hall broadcasts a DOGE transaction through either of its operators.

A DOGE deposit can be [mined again under another ID](FBSP1V6_SwapDealer.md#one-payment-under-several-transaction-ids), while its order and settlement reference keep the first one. The hall may know only the later ID. The dealer then adds one field to the delivery record:

| Field | Value |
|---|---|
| `deposit` | The deposit's transaction bytes as first mined, in hex |

The hall accepts the order only if these bytes hash to the transaction ID in the order, and spend the same coins and have the same outputs as a payment it has observed to that dealer. Every other check is unchanged. A dealer sends the field only for a DOGE order that the hall doesn't know by its ID.

### Hall fees

Each swap dealer owes the hall the `hallFee` of its completed swaps and pays it on its own, under the [fee payment rules](FBSP1V6_SwapDealer.md#fee-payments) of FBSP1V6. They apply to a dealer whose service lists that version. The hall sends no invoice. It computes the debt from the same public data and finds the payments by their references.

**What the hall sets.** Only `params.feeMinimums`, per asset, in decimal strings of base units:

```json
"feeMinimums": {"FCH": "1000000000", "DOGE": "100000000", "BCH": "50000"}
```

Each value is positive, without sign, leading zero or fraction. An asset that isn't listed is not collected. The dealer applies the larger of this value and its own 1% limit. A change counts after 1,440 FCH blocks. The hall can't set the rate: `hallFee` is the dealer's.

**Where it is paid.** To the address of the hall's `dealer` on each chain. Before a hall lists this document, its operator makes sure that this key can be used to spend on every chain it collects on.

**Not a top-up.** FAPI4 credits a payment to the hall's `dealer` to the payer as balance for priced calls. A payment with a fee reference is a hall fee and gives no such balance. A dealer's payment without the reference is a top-up and pays no fee.

**What the hall keeps** for each dealer and asset: the fee earned, the payable part, the amount paid, the number of the next payment and one of these states:

| State | Meaning |
|---|---|
| `NONE` | The hall collects nothing in this asset, or the dealer doesn't follow FBSP1V6 |
| `ACCRUING` | The payable amount is below the minimum that counts |
| `DUE` | The minimum is reached. The dealer has 259,200 seconds from the due time. |
| `OVERDUE` | That time has passed, and no payment that covers the due fee is in a block |
| `CLOSED` | The dealer has left this hall and paid, or the rest is too small to be owed |

- **The clock stops** while the hall isn't serving the pair, or while the pair is frozen or settling a loss.
- **A payment counts** when it is signed by the dealer key, carries the expected reference, and pays an address that applied. It is final with the asset's published `confirmations`. What counts is the amount really received.
- **An overdue dealer** is left out of `swap_hall.dealers` and `swap_hall.pairs`, unless the caller asks for all. It returns as soon as its payment is in a block.
- **The hall keeps serving an overdue dealer's orders.** It relays every payout, refund and transfer as before, also for payments made after the dealer was left out, and answers `swap_hall.payment` and `swap_hall.history`. A hall must never delay a customer's settlement over a fee.
- **When in doubt, the dealer stays listed.** A gap in the hall's own reading, or two sources that differ, never makes a dealer overdue.

### Relaying a fee payment

A dealer sends a fee payment with `swap_hall.deliver`, in a delivery record with these fields:

| Field | Value |
|---|---|
| `network` | The asset's chain: `FCH`, `BCH` or `DOGE` |
| `order` | `dealerSid\|asset\|hallSid\|number`, or `dealerSid\|asset\|dealerSid\|number` for the owner alone |
| `action` | `fee` or `ownerfee` |
| `rawTx` | The signed transaction, in hex |

Before relaying, the hall checks that:

1. the caller is the dealer named in `order`, and every input is a confirmed coin of that dealer, signed by its key;
2. the outputs are those of [the transaction](FBSP1V6_SwapDealer.md#the-transaction), in that order, and nothing else;
3. the reference is the digest of `order` and `action`, and `number` is the next one or that of this same payment;
4. the hall's output goes to an address that applies, and the owner's to the dealer's applicable destination;
5. neither amount is more than what that side has earned and not been paid, counted over all completed swaps the hall has seen;
6. the network fee is `feeRate` × the size, and every output reaches `minOutput`.

If only the fifth check fails because the hall has not read far enough, it answers 503 and the dealer sends the same record later. A coin that an undelivered payout needs is never a reason to refuse: the dealer decides which coins it spends. The call stays idempotent.

### The hall's own money

The hall's `dealer` receives the callers' top-ups and the hall fees. What it does with them is the operator's own business and not part of a swap. A hall that handles them automatically should follow these rules:

- **Its costs.** It reads its upstream FAPI servers under its own key. When its credit at one falls below 1% of that server's published minimum payment, it pays that minimum, at most 0.1 FCH at a time. It pays only servers its operator has allowed.
- **Its owner.** Above a threshold the operator sets per asset, it sends the rest to the owner of the hall's service, whose address it takes from the chain, and keeps a small float for its costs.
- **One payment at a time.** It saves the bytes first and repeats only the same bytes.
- **Nothing else.** The hall's signer makes no other payment. The operator can switch either one off.
- **Relaying never waits for this.** A hall without money still relays.

### Finding payments

A dealer finds new payments by its own scan of two independent sources for each chain, as [SwapDealer](FBSP1V6_SwapDealer.md#direct-payment) requires. This version offers no order feed and no payment hint. A wallet pays the dealer's address directly, and nothing it sends to the hall can change an order.

## Example

A wallet finds the hall from the dealer's `params.swapHallId` and checks the hall's identity. It calls `swap_hall.dealers` and shows the terms, reserves and exposure limit. The user pays the dealer. The wallet then calls `swap_hall.payment` with the transaction ID and follows the order to its settlement, without an account or a balance.

The dealer phone sees the deposit in its own scan and decides it. It signs and journals the payout, then calls `swap_hall.deliver` with the record. The hall relays the payout. Until the payout confirms, each later `swap_hall.payment` shows the settlement transaction.

After many swaps the hall shows the dealer's FCH fee as `DUE` with 10 FCH payable and the next number 3. In its next quiet round the phone signs payment 3 and delivers it with the action `fee`. The hall checks and relays it. With the payment in a block, `swap_hall.fees` shows it, the next number is 4 and the state is `ACCRUING`.

## Security considerations

Those of FBSP2V3 apply. In addition:

- **Hall identity:** a wallet must check the FUDP peer against the published `dealerPubkey`. An endpoint answering under another key is not the hall, whatever it returns.
- **What the hall's answers prove:** like any hall report, they are not chain evidence. Settlement status still comes from the public chains.
- **Dealer calls:** possession of the dealer key is what admits a dealer call. A stolen dealer key can deliver only payments the hall's checks accept, and it can spend the dealer balance directly anyway.
- **DOGE operators:** both could leave out the same payment. The hall then doesn't show it, and the dealer's own scan doesn't depend on the hall.
- **Free calls:** a hall should rate-limit them by peer.
- **Overdue is the hall's word:** a hall could wrongly leave out a dealer. It can't harm an order by it, and anyone can recompute the debt from the chains. A dealer can move to another hall.
- **The hall's key holds money:** it is on a server that is always online. Low thresholds for sending money to the owner keep a theft small. The dealers' reserves can't be spent with it.
- **Charging:** the per-KB charge applies to the bytes FAPI counts for the call. A wallet that wants to avoid priced calls can use only the free ones.

## Versioning

| Date | Change |
|---|---|
| 2027-01-01 | FBSP2V6. Hall fees are paid to the hall's `dealer` from the published `feeMinimums` on. New free call `swap_hall.fees`, the optional parameter `all`, and the relay of fee payments. An overdue dealer is not listed, but its orders are still served. Supersedes [FBSP2V5](FBSP2V5_SwapHall.md). |
| 2026-12-29 | FBSP2V5. A hall can serve FCH/DOGE beside FCH/BCH. New free call `swap_hall.pairs`, an optional `pair` parameter, DOGE as a payment network, and the `deposit` field for a DOGE payment mined under another ID. Supersedes [FBSP2V4](FBSP2V4_SwapHall.md). |
| 2026-12-28 | FBSP2V4. The hall is a FAPI service hosting `SWAP_HALL@No1_NrC7` over FUDP. This replaces FBSP2V3's HTTP interface and its registration and connection rules. Dealers are admitted by their FUDP key. Priced reads follow FAPI4, and payment lookups are free. An existing hall migrates by an FEIP5 update of its SID. Supersedes [FBSP2V3](FBSP2V3_SwapHall.md). |

## Related protocols

FEIP5V3, FEIP11V1, FUDP, FAPI1, FAPI4, FAPI5, and [SwapDealer](FBSP1V6_SwapDealer.md).

## Reference implementation

SwapHall: `HallFapi` and `SwapComponent`, on FC-JDK with external components. Hall fees are not implemented yet.
