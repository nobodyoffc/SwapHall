# FBSP2V3_SwapHall

## Contents

[Summary](#summary) · [Specification](#specification) · [Example](#example) · [Security considerations](#security-considerations) · [Versioning](#versioning)

## Summary

| Field | Value |
|---|---|
| Title | SwapHall |
|Type|FBSP|
|SN|2|
|Ver|3|
|Category|API|
|Status|Draft|
|Author||
|Created|2026-12-15|
|PID||

Local working draft. Serial number provisional. No publication or live deployment.

## Abstract

SwapHall scans the payment addresses of all registered dealers it serves, gives each dealer its orders, relays locally signed deliveries and provides history, availability and reserve evidence. Customers can use a compatible wallet without connecting to the hall.

## Motivation

A phone needs no fixed IP or incoming webhook. A shared scanner can recover missed payments even when neither phone is online. An ordinary payment works without a prior wallet session.

## Specification

### Registration and connections

SwapHall is a separate project built on FC-JDK. The hall owner publishes a distinct FEIP5 service of type `SWAP_HALL@No1_NrC7`, with its operating FID and public key in the standard `dealer` and `dealerPubkey` fields, its public HTTPS API endpoint, the supported document DIDs in the array `params.protocolDids` (as in [SwapDealer](FBSP1V3_SwapDealer.md#service-parameters)) and its owner fee destinations per asset in `params.feeDestinations`. Before release settle its exact placement in FEIP5 for an HTTP-facing service. Resolve the FEIP11 name to the exact SwapHall document DID and require it in `params.protocolDids` using the [SwapDealer resolution rules](FBSP1V3_SwapDealer.md#resolving-the-protocol). Do not advertise a public FUDP endpoint unless one actually exists.

MySwap and MyCoins use HTTP over TLS for the hall and APIP. The hall is an upstream FAPI client for FCH and FEIP, using FUDP where required. For other assets it uses the relevant providers. Keep APIP and FAPI service identity, balances and credentials separate. Require authenticated dealer sessions, replay protection and signed delivery records. Public notification cannot authorize spending.

### Registration and availability of dealers

- Discover active, supported SwapDealer services naming this hall by `params.swapHallId`. Verify the owner whitelist, dealer master, pair key, distinct vault key, asset definitions and public fee schedule. Confirm both owner fee destinations. A hall operator may also own a dealer. Disclose that relationship. No collateral or guarantee is implied.
- Follow [FEIP5 updates](FBSP1V3_SwapDealer.md#service-updates) for each SID. Display current verified terms and keep accepted publication and update records with their transaction IDs and block context. For each deposit identify the revision at input inclusion and check it again before relay. Show that revision in history, even when the current fee has changed. Monitor service availability separately. A fee change needs no replacement address.
- Start a durable scan for every dealer this hall registers, covering both sides of every pair and the related vault and Recovery addresses. Keep historical Recovery addresses under observation until their claims are resolved. Scan while the phone is offline, the dealer is temporarily paused or the wallet sends no hint. Show readiness separately. Remove stale dealers from available offers.
- Keep monitoring outstanding obligations when an owner is removed or a service is retired. Agree a public retention and handover rule. Preserve the payment index across migrations so a new hall cannot create a second settlement.
- On reconnect resume the same orders and deadlines. Report [capacity and downtime](FBSP1V3_SwapDealer.md#availability-and-delivery-capacity) separately. Reconcile prior commitments before relaying refunds. Never instruct a dealer to issue a refund merely because a payout is overdue.

### Mandatory discovery

1. Record start blocks and canonical checkpoints for each network. Track each registered address and relevant token contract. Use webhooks, block feeds or indexed address queries for speed. Periodically reconcile from a durable height and block hash with overlap. History must include spent outputs and all relevant account movements. Balance differences or an unspent-only list can miss payments.
2. Verify chain continuity. Page to completion, persist each discovered movement and advance its cursor together. On a gap, lag or conflicting block, expose incomplete coverage, suppress readiness, rescan and reconcile before new signing. Never erase an outgoing obligation on rollback.
3. Apply [payment identities](FBSP1V3_SwapDealer.md#payment-identity-and-recipient) and [transfer classification](../VAULT_REVIEW.md#transfer-classification). Join wallet hints and scans on the same chain event. Detect change, service transfers and prior deliveries. A transaction ID alone may identify multiple outputs. Include confirmed [vault donations](../VAULT_REVIEW.md#vault-donations) in reserves immediately and once. Keep them outside the swap feed, refund queue, volume and fees.
4. Publish new orders through a durable dealer feed. Under the [ordering proposal](FBSP1V3_SwapDealer.md#proposed-execution-order), a scheduled scan records the prior and current heights and hashes for every network. Identify the complete event set across all pages before pricing. Notifications, pagination and reconnects never define a scan boundary. The phone can use an outbound long poll and resume from its last saved cursor. Acknowledge delivery only after durable storage. Repeating a page must not repeat a trade.
5. Accept signed transactions over the authenticated dealer connection, including the owner's offline-signed Recovery refund. Check the signer, purpose, recipients, amounts and prior attempts. Require the correct [order reference](FBSP1V3_SwapDealer.md#settlement-reference) on each payout, transfer into Recovery and refund. Other operations carry none. Persist the expected transaction ID before relay. Reconcile ambiguous responses and confirm the actual chain result. Never request a second signature merely because a relay timed out.

### Proposed HTTP interface

These are illustrative operations for discussion. No customer endpoint is required to place a swap.

| Request | Purpose |
|---|---|
| `GET /dealers` | Pair addresses, applicable service revisions, fee schedule, availability, limits and indicative rates |
| `POST /payments/notify` | Optional public hint containing network and transaction ID. Return a receipt for the hint only. |
| `GET /payments/{network}/{txid}` | Matching credits, original order IDs, status, payout or refund IDs, any transfer into Recovery and recipient verification evidence |
| `GET /dealer/orders?after=…` | Authenticated resumable order feed, including corrections |
| `POST /dealer/deliveries` | Authenticated, idempotent relay of locally signed payments with economic evidence |
| `GET /dealers/{sid}/history` | Public sequence, reserves, fees, settlements, statistics and coverage gaps |

Rate-limit and deduplicate hints to protect provider quotas. Never let an untrusted caller specify the payout address, amount, fee revision or priority. Do not use a client-submitted proof as the sole source of payment data.

### Public verification and history

Display [public reserves](FBSP1V3_SwapDealer.md#public-reserves) by asset as the sum of confirmed dealer and vault balances. Supply both balances and block references so wallets can check the sum. Accrued fees remain included until paid. Distinguish observed unconfirmed transfers, confirmed deposits still awaiting action, and missing provider coverage. Publish the amounts used in pricing separately when pending events cause a difference. Never label a balance-based estimate a guaranteed payout.

Derive the [wallet-visible settlement status](FBSP1V3_SwapDealer.md#wallet-status-from-public-chains) from the same public evidence available to a third party. The hall can cache results and transaction references. Access to this cache is optional. Neither an API response nor a private receipt can establish a paid or refunded result. The dealer still uses the hall for order intake and delivery.

Label operational details such as verification, signing, relay attempts and manual review as hall reports. Never represent them as on-chain observations. Keep pending, disputed and refunded payments outside successful volume.

Under the [first input rule](FBSP1V3_SwapDealer.md#first-input-rule), independently reconstruct the recipient from the serialized payment. Verify the whole payout or refund goes to that recipient before relay. An API's ordering of sender addresses has no authority. Different funding keys alone do not make a payment ambiguous.

For [Recovery](FBSP1V3_SwapDealer.md#recovery), index both transfers by the original deposit identity. Verify the dealer-signed `hold` into the historical Recovery address before accepting the owner's `refund` signed by that Recovery key. Expose both transaction IDs. Keep the order outstanding until the customer refund is verified. If a recipient depends on private evidence, label the public result **recipient unverified**. Never infer customer control from a matching reference.

Use a single durable order record across both signers. Once a transfer into Recovery is authorized, block an ordinary dealer settlement for that order and reconcile unknown broadcasts. A payout, direct refund and refund from Recovery are mutually exclusive. Deduplicate repeated observations of the same transaction. Flag competing transactions or removal of a verified link for reconciliation.

Verify [refunds and dust](FBSP1V3_SwapDealer.md#refunds-and-dust) against the original input and published service revision. Compute the [refund fee](FBSP1V3_SwapDealer.md#network-fees) from that revision's `feeRate` for the input asset. Before relay require the linked refund to return exactly the positive difference between input and fee, and every output to be at least the chain's `minOutput`. Report an observed mismatch as disputed. Never substitute a live fee estimate or a newer schedule. For forfeited dust, expose the deposit identity, applicable charge, full amount retained and position. There is no refund transaction or second balance increase. Report dust separately from swaps, refunds, fees and eligible deadline orders. An unbroadcast payment, timeout or unresolved transfer alone never proves forfeiture.

For payments carrying a supported deadline, derive the [on-time payout rate](../ORDERING_REVIEW.md#on-time-payout-rate) from confirmed deposits and linked settlements. Display counts by dealer, direction and reporting window, including overdue orders and refunds. Exclude payments with no deadline. The hall and independent wallets use the payout's inclusion block time. This measures observable delivery performance. It cannot prove when the dealer privately executed the trade and requires no extra FCH publication.

For the ordering trial, publish the scan boundaries and complete event positions in the existing history response. Distinguish [missing events, replay mismatches and incomplete evidence](../ORDERING_REVIEW.md#what-can-be-checked). Never infer a pricing violation from payout confirmation order alone. Chain-only verification of delivery remains independent of the hall. Reproducing the historical cross-chain pricing order also requires the scan boundaries.

Collect evidence from scanning and ordinary relay requests. No dealer history upload module. Serve the signed decision, execution revision, per-chain cutoffs, input and output identities, reserves, fees and corrections needed to [replay the ledger](../VAULT_REVIEW.md#independent-verification). Keep credentials, private disputes and raw pending transactions out of public results. Disclose that linking the two transfers reveals cross-chain trading activity.

### Checking published terms

MyCoins and SwapHall can independently compare actual performance against the on-chain service. Each observation identifies the deposit, relevant FEIP5 publish or update transaction, rule checked, expected value, observed value and supporting transaction or replay evidence. Changing a fee through FEIP5 is an ordinary service operation. A discrepancy concerns an actual departure from the applicable terms.

For example, a 5,000-unit refund subject to a 1,000-unit charge must return 4,000. If the linked transfer returns 3,500 because the dealer used a later 1,500-unit charge, show the 500-unit shortfall. Preserve the actual transfer as evidence. A discrepancy cannot by itself authorize another payment.

**Proposed statistics.** For each rule, pair, direction and time window, count each deposit once. Show matches, verified mismatches and incomplete cases. The mismatch rate is verified mismatches divided by matches plus verified mismatches. Show the sample size and coverage. With no checkable cases display insufficient data. Recompute on reorganizations.

Separate on-chain checks such as refund amount and specified minimum output from pricing checks requiring the recorded reserve sequence. Report missing history, ambiguous recipients and incomplete scans separately. An unresolved payment stays visible in outstanding counts. A late payout affects the [on-time rate](../ORDERING_REVIEW.md#on-time-payout-rate). Its block time alone cannot establish when the dealer committed to it.

### Economics

Each dealer sets `params.hallFee` on its own FEIP5 SwapDealer service. The hall verifies and displays that dealer's rate without overriding it. On success the entire hall fee accrues to the designated hall owner. The full `swapFee` belongs to the dealer service owner. Use the applicable service revision even after a change of hall. The dealer pays accumulated balances under the [proposed threshold rules](../ECONOMICS.md#threshold-settlement).

Notification never changes the fee or creates minimum-output protection. The hall pays its own upstream FAPI and other provider bills. Any separate HTTP query billing requires an explicit policy. A swap works without a customer FAPI recharge, paid notification or app account.

## Example

A dealer phone loses connectivity. A wallet pays without contacting the hall. The scanner saves the deposit. On reconnect the dealer reads the missed entry, checks two independent sources and sends a signed delivery through the hall. If the response is lost, the same order and transaction are reconciled. A later hint cannot trigger another payment.

## Security considerations

The hall is mandatory for normal dealer intake and relay, so an outage can delay all attached dealers. Do not silently bypass it. Preserve signed work, backfill missed blocks and recover by the same identities. An independent node or observer can check visible transfers. A hall can still delay or omit events. Show the last scanned block and latest verifiable execution, and suspend new offers on gaps.

## Versioning

| Date | Change |
|---|---|
| 2026-12-17 | HTTP-facing direct-payment scanner and relay supersede the [negotiated-order draft](../archive/2026-12-16/protocols/FBSP2V1_SwapHall.md). |
| 2026-12-17 | Track owner updates and report discrepancies against the applicable on-chain terms. |
| 2026-12-17 | Track transfers into Recovery and owner-signed refunds by the original order ID. |
| 2026-12-24 | Hall publication fields as published for the pilot (hall `087c9109…5c7b`): operating key in `dealer`/`dealerPubkey`, DIDs in `params.protocolDids`, fee destinations in `params.feeDestinations`. |
| 2026-12-24 | FBSP2V2. Refund fees come from the dealer's published `feeRate` and outputs are checked against `minOutput`, as in [FBSP1V2](FBSP1V2_SwapDealer.md). Supersedes [FBSP2V1](FBSP2V1_SwapHall.md). |
| 2026-12-25 | FBSP2V3. Follows [FBSP1V3](FBSP1V3_SwapDealer.md): a payment below the dust cutoff may be swapped, so the hall accepts dust only as the dealer's decision at its ordered position. Supersedes [FBSP2V2](FBSP2V2_SwapHall.md). |

## Related protocols

FEIP5V3, FEIP11V1, FAPI BASE and [SwapDealer](FBSP1V3_SwapDealer.md).

## Reference implementation

A standalone project is planned. No hall service is deployed by this draft.
