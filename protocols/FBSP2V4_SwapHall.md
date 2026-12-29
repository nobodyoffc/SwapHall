# FBSP2V4_SwapHall

## Contents

[Summary](#summary) · [Specification](#specification) · [Example](#example) · [Security considerations](#security-considerations) · [Versioning](#versioning)

## Summary

| Field | Value |
|---|---|
| Title | SwapHall |
|Type|FBSP|
|SN|2|
|Ver|4|
|Category|API|
|Status|Draft|
|Author||
|Created|2026-12-28|
|PID||

Draft for review. Once published, the file is frozen and pinned by its DID.

## Abstract

SwapHall is a FAPI service. It hosts the `SWAP_HALL@No1_NrC7` component on FUDP, the same way FAPI servers host BASE or DISK. Wallets find it on chain and read dealers, terms, payments and history with the FAPI clients they already have. Dealers send their signed deliveries to it under their own keys. Priced reads use FAPI's own accounts.

## Motivation

[FBSP2V3](FBSP2V3_SwapHall.md) proposed an HTTP interface. A public HTTP interface needs a domain, TLS certificates and dealer tokens, and it gives wallets a second kind of API to trust beside FAPI. FUDP already authenticates both peers by their keys. FAPI already defines discovery (FAPI5V1_ServiceDiscovery), request and response formats (FAPI1V1_CoreProtocol) and per-KB charging (FAPI4V1_Economics). Making the hall a FAPI service reuses all of them.

## Specification

Everything in [FBSP2V3](FBSP2V3_SwapHall.md) applies, except its [registration and connections](FBSP2V3_SwapHall.md#registration-and-connections), its [proposed HTTP interface](FBSP2V3_SwapHall.md#proposed-http-interface) and the query billing in its [economics](FBSP2V3_SwapHall.md#economics). This version replaces those three parts with the sections below. Scanning, verification, history and the relay checks are unchanged.

### Publication

The hall owner publishes an FEIP5 service with these fields:

| Field | Value |
|---|---|
| `type` | `FAPI@No1_NrC7` |
| `components` | `["SWAP_HALL@No1_NrC7"]` |
| `home.api` | The FUDP endpoint, `fudp://host:port` |
| `dealer`, `dealerPubkey` | The hall's operating FID and its public key. The hall's FUDP node runs under this key. |
| `pricePerKB` | The price of priced calls, in FCH per KB, as in FAPI4. Optional: without it every call is free. |
| `params.protocolDids` | Includes this document's DID |
| `params.feeDestinations` | The hall owner's fee destination for each asset, as in FBSP2V3 |

A hall published under FBSP2V3 moves to this version by an FEIP5 update of its existing SID. Dealers name their hall by that SID in `params.swapHallId`, so the update keeps every registration valid.

A wallet finds halls by searching active services of type `FAPI@No1_NrC7` whose `components` include `SWAP_HALL@No1_NrC7`. Alternatively, it starts from a dealer's `params.swapHallId`. Before using a hall, the wallet:

- connects to `home.api`;
- requires the FUDP peer to be the published `dealer`, with the published `dealerPubkey`;
- resolves `params.protocolDids` by the [SwapDealer resolution rules](FBSP1V3_SwapDealer.md#resolving-the-protocol).

The hall is itself a FAPI client for FCH and FEIP. It reads the chain from pinned upstream FAPI servers, and pays for that service itself. For other assets it uses the relevant providers. It keeps its service identity and balances separate from those of its upstreams.

### Calls

All calls use FAPI1 requests and responses over FUDP. A call's parameters are a JSON object, and a successful response carries its result as `data`. Whole numbers are JSON integers, in base units.

| Call | Parameters | Who | Price | Result |
|---|---|---|---|---|
| `swap_hall.health` | none | anyone | free | Coverage, the last scanned block of each chain, and whether the hall is serving |
| `swap_hall.dealers` | none | anyone | free | For each registered dealer: the service and revision in effect, pair addresses, fees, `feeRate`, `minOutput`, confirmations, exposure limit, public reserves with their dealer and vault parts, availability, and the scan status they come from |
| `swap_hall.payment` | `network` (`FCH` or `BCH`), `txid` | anyone | free | Each credit of that transaction to a dealer: order ID, kind, amount, position, revision, decision, settlement transaction and status, as FBSP2V3's `GET /payments/{network}/{txid}` |
| `swap_hall.history` | `sid`, optional `after` and `limit` | anyone | `pricePerKB` | One page of a dealer's public history, with its scan rounds, as FBSP2V3's `GET /dealers/{sid}/history` |
| `swap_hall.status` | none | the hall's registered dealers | free | The caller's dealer SID, the hall's FID, and whether the hall is serving |
| `swap_hall.deliver` | the delivery record | the hall's registered dealers | free | The relay outcome |

A customer's own lookup is free, so a payment can be checked without an account at the hall. Priced calls use FAPI4's accounts. The caller tops up by paying the hall's `dealer` FID, and the hall's credit allowance applies. Fees for priced calls belong to the hall owner. A swap never requires a priced call.

Errors use FAPI codes:

| Code | Meaning |
|---|---|
| 400 | Malformed parameters |
| 402 | A priced call without enough balance |
| 403 | A dealer call from a key that is not a registered dealer of this hall |
| 404 | An unknown dealer or operation |
| 503 | The hall is not serving, for example while both chains are not yet current |
| 500 | The call failed inside the hall |

A refused or failed `swap_hall.deliver` is not a relay. A 500, or no answer, leaves the outcome unknown.

### Dealer connections

A dealer is identified by the FUDP key it connects with. The hall accepts dealer calls only from the `dealer` FID of a SwapDealer service registered with it under [FBSP2V3](FBSP2V3_SwapHall.md#registration-and-availability-of-dealers). There are no tokens or sessions to manage. A change of dealer key takes effect with the dealer's FEIP5 update.

`swap_hall.deliver` takes the same signed delivery record as FBSP2V3's `POST /dealer/deliveries`. The hall applies the same checks before relaying. It is idempotent: the same record gives the same outcome, and the hall never asks for another signature. The dealer saves the record before sending it. On an unknown outcome, it sends the same record again until the hall answers.

A dealer finds new payments by its own scan of two independent sources for each chain, as [FBSP1V3](FBSP1V3_SwapDealer.md#direct-payment) requires. This version offers no order feed and no payment hint. A wallet pays the dealer's address directly, and nothing it sends to the hall can change an order.

## Example

A wallet finds the hall from the dealer's `params.swapHallId` and checks the hall's identity. It calls `swap_hall.dealers` and shows the terms, reserves and exposure limit. The user pays the dealer. The wallet then calls `swap_hall.payment` with the transaction ID and follows the order to its settlement, without an account or a balance.

The dealer phone sees the deposit in its own scan and decides it. It signs and journals the payout, then calls `swap_hall.deliver` with the record. The hall relays the payout. Until the payout confirms, each later `swap_hall.payment` shows the settlement transaction.

## Security considerations

Those of FBSP2V3 apply. In addition:

- **Hall identity:** a wallet must check the FUDP peer against the published `dealerPubkey`. An endpoint answering under another key is not the hall, whatever it returns.
- **What the hall's answers prove:** like any hall report, they are not chain evidence. Settlement status still comes from the public chains.
- **Dealer calls:** possession of the dealer key is what admits a dealer call. A stolen dealer key can deliver only payments the hall's checks accept, and it can spend the dealer balance directly anyway.
- **Free calls:** a hall should rate-limit them by peer.
- **Charging:** the per-KB charge applies to the bytes FAPI counts for the call. A wallet that wants to avoid priced calls can use only the free ones.

## Versioning

| Date | Change |
|---|---|
| 2026-12-28 | FBSP2V4. The hall is a FAPI service hosting `SWAP_HALL@No1_NrC7` over FUDP. This replaces FBSP2V3's HTTP interface and its registration and connection rules. Dealers are admitted by their FUDP key. Priced reads follow FAPI4, and payment lookups are free. An existing hall migrates by an FEIP5 update of its SID. Supersedes [FBSP2V3](FBSP2V3_SwapHall.md). |

## Related protocols

FEIP5V3, FEIP11V1, FUDP, FAPI1, FAPI4, FAPI5, and [SwapDealer](FBSP1V3_SwapDealer.md).

## Reference implementation

SwapHall: `HallFapi` and `SwapComponent`, on FC-JDK with external components.
