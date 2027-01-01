# FBSP1V6_SwapDealer

## Contents

[Summary](#summary) · [Specification](#specification) · [Example](#example) · [Security considerations](#security-considerations) · [Versioning](#versioning)

## Summary

| Field | Value |
|---|---|
| Title | SwapDealer |
|Type|FBSP|
|SN|1|
|Ver|6|
|Category|Exchange|
|Status|Draft|
|Author||
|Created|2027-01-01|
|PID||

Approved by the owner on 2027-01-01. It applies to a dealer service only while that service lists this document's DID in `protocolDids`. Otherwise the newest earlier version listed there applies: [FBSP1V5](FBSP1V5_SwapDealer.md), [FBSP1V4](FBSP1V4_SwapDealer.md) or [FBSP1V3](FBSP1V3_SwapDealer.md). An FCH/DOGE service must list this version or FBSP1V5.

One thing changes: the dealer [pays out the fees](#fee-payments) it has earned for the hall and for its owner. Swaps, prices, refunds and customers' wallets work as in FBSP1V5.

## Abstract

One owner operates one bidirectional pair per service. A supported external payment to a dealer address starts a swap. A prior conversation with the wallet is unnecessary. A registered [SwapHall](FBSP2V6_SwapHall.md) discovers deposits and delivers the locally signed results. Vault deposits fund the pool. Only the owner may withdraw capital.

## Motivation

Make ordinary wallet sends sufficient, keep the dealer's signing key on the phone and let independent observers reconstruct the results. A dealer address is dedicated to trading. It must never also serve as a personal address or the address of a legacy NaSaSwap service.

## Specification

### Roles and registration

The owner signs an unchanged FEIP5V3 Service publication of type `SWAP_DEALER@No1_NrC7`. The publish transaction ID is `dealerSid`. Set `dealer`, `dealerPubkey` and `services` in the standard fields. Include the named hall in `services`. Require the dealer's FEIP6 master to equal the owner before activation. With a [start height](#start-heights) it may follow the publication. This declaration is permanent. Check for conflicts before signing. Never include a private key in either publication.

### Service parameters

SwapDealer defines the following proposed fields in FEIP5 `data.params`. Rates are public. Encoding and cross-chain timing require approval before deployment.

| Field | Meaning |
|---|---|
| `protocolDids` | Array of the exact supported protocol DIDs, each 64 lowercase hexadecimal characters, distinct, at least one. A verifier requires the DID of the document it implements to be listed. |
| `swapHallId` | Mandatory SwapHall service SID |
| `vaultPubkey` | Dedicated offline vault public key for this pair |
| `recoveryPubkey` | Dedicated public key for the pair's Recovery addresses. The owner keeps its private key offline. |
| `pair` | The two assets: `["FCH","BCH"]` or `["FCH","DOGE"]`. It never changes for a service. Each asset is the coin of its main network, in base units of 1/100,000,000, at P2PKH addresses. |
| `amm` | Deterministic curve and version, initially constant product |
| `swapFee` | Dealer-set rate payable in full to the swap owner |
| `hallFee` | Independent dealer-set rate payable in full to the hall |
| `maxExecutionDelaySec` | Published maximum time to commit a swap, including ordinary payments during an outage. Proposed unit is whole seconds. |
| `feeDestinations` | Optional. The swap owner's address for each asset, where `swapFee` is paid. See [fee payments](#fee-payments). |
| `limits` | Per asset: confirmations, fee rate, minimum output and exposure share. See [published asset limits](#published-asset-limits). |
| `start` | Optional. One block height per asset of the pair, as decimal strings, such as `{"FCH":"3600000","DOGE":"6540000"}`. Only payments in later blocks are swaps. See [start heights](#start-heights). |

Fees go to the verified hall service and the verified owner of the dealer service, at destinations taken from their on-chain records. A public payment hint cannot change the beneficiary.

### Service updates

The owner may change fees, limits and other parameters with an owner-signed FEIP5 `update` for the existing `dealerSid`. An ordinary fee change requires no replacement address. Send the complete service configuration, including the full `params` object. The reference parser replaces these fields on update. A revision's fee rates and minimum outputs never change within it.

MyCoins checks Freecash before displaying terms and again before signing a payment. Show changed terms before proceeding. SwapHall follows service history while scanning, checks the applicable terms before relay and rechecks them when auditing. MySwap verifies them independently before committing. A verified cache can serve reads through a known canonical tip. Refresh stale information and invalidate affected entries on a fork. A hall response alone cannot establish the terms.

Keep the stable `dealerSid` and identify the applicable configuration by the transaction ID of its accepted FEIP5 `publish` or `update`. The service's `lastTxId` can also change on a rating. Check `stop`, `recover` and `close` separately for availability. Verify changes to keys, pair identity, protocol support and hall assignment before activating them. Preserve historical addresses and outstanding obligations.

**Agreed inclusion rule.** Apply the parameters in effect at the payment's inclusion in the canonical input chain. No advance notice period applies. Retain that revision through confirmation, execution, downtime and any refund. Price the swap from the reserves when its turn arrives. A change between broadcast and inclusion can affect the payment. MyCoins should make that clear before sending.

- **FCH payment.** Use the latest accepted service publication or update strictly before the deposit in Freecash block height and transaction index order. In the same block an update at index 5 applies to a payment at index 6, while a payment at index 4 keeps the previous terms.
- **Other input networks, proposed convention.** Use the latest accepted revision in Freecash chain order whose block timestamp is at or before the input's inclusion block timestamp. This gives FCH priority on a tie, matching the proposed ordering convention. Do not use the timestamp of a later confirmation block.

Record the input block and the Freecash history checked for the decision. [Block clocks](https://developer.bitcoin.org/reference/block_chain.html) cannot prove real-time ordering across chains. If history is incomplete or an apparent later change with an earlier timestamp conflicts with a saved decision, flag the case for reconciliation. Recheck any affected terms and signed transfers on a reorganization. Never automatically reprice a committed swap or issue a replacement payment. See [trial cases](service-vectors.json).

### Start heights

A service that publishes `start` begins at the end of those blocks, one on each chain. This lets the owner register the dealer key, fund the dealer and make tests first, and lets a key with a history serve a new dealer.

- **Up to the start block**, included, no payment to the dealer address is a swap and none is owed anything under this service. What the dealer and vault addresses hold at the end of that block is the opening reserve, whoever sent it.
- **After the start block**, every external payment to the dealer address is a swap request, as in [direct payment](#direct-payment).
- **Without `start`**, swaps begin with the service's publication: on FCH after its block position, on the other chain from its block time on.

The dealer, its hall, a wallet, an auditor and a ledger rebuilt from the chains all apply the same start.

The owner sets it under these rules. A verifier rejects a service that breaks one:

1. `start` comes with the `publish` operation, and names exactly the two assets of the pair. The service names this document in `protocolDids`. An update can't add it to a service published without it or remove it. Restarting a running service is not defined in this version.
2. It is in the future when published. The FCH height is above the block of the publication. On the other chain, each of the 11 blocks ending with the start block has a later timestamp than the publication's block. The median time rule then keeps every later block's timestamp above the publication's, so terms always exist for a swap.
3. An update can only postpone it, and only before it is reached on both chains: neither height gets lower, the update is in an FCH block below the earlier FCH start, and the earlier start block of the other chain has a later timestamp than the update's block. The new heights again satisfy rule 2, measured from the update. Every other update repeats `start` unchanged.

**A key with a history.** A dealer or vault key that another SwapDealer service has named may be used again only when that service had the same pair, is closed, and was last changed below the new FCH start. Its settled and unsettled orders stay under the old service. A payment therefore belongs to one service at most. Avoid a dealer key that people already pay for other reasons: after the start, each such payment is swapped.

**Wallets** must not pay a dealer before its start is reached on the paying chain with the published `confirmations`, since an earlier payment is the owner's money. Show the start with the terms.

### Network fees

The customer pays the network fee of the simplest transaction that can deliver to them, at the published `feeRate` (base units per byte) of the chain it is sent on, from the revision in effect at the deposit's inclusion. The same rule holds on every chain:

| Bytes | FCH, BCH | DOGE |
|---|---|---|
| Input | 141 | 148 |
| Refund, one input and one output | 10 + 141 + 34 + 75 = 260 | 10 + 148 + 34 + 75 = 267 |
| Payout, one input and two outputs | 10 + 141 + 2 × 34 + 75 = 294 | 10 + 148 + 2 × 34 + 75 = 301 |

- **Refund.** One input (the deposit itself), the customer's output and the [settlement reference](#settlement-reference): `feeRate` × the refund size. The customer receives the payment minus this fee. A refund spends only its deposit coin, so its actual fee equals the charge and it has no change.
- **Payout.** One input, the customer's and the change's outputs and the reference: `feeRate` × the payout size. The customer receives the gross output minus this fee, and `minOut` is checked against that net.

An input is a compressed P2PKH input. On FCH and BCH its signature is a 65-byte Schnorr signature. DOGE has only ECDSA signatures, whose size varies, so 148 bytes is the largest one with a low S value. A DOGE transaction can be a few bytes smaller than its charge, never larger. An output is P2PKH (34 bytes) and the reference output is 75 bytes. At the trial rates a refund costs 260 units and a payout 294 on FCH and BCH, and 534,000 and 602,000 units on DOGE (0.00534 and 0.00602 DOGE).

The dealer pays the actual network fee of every transaction at the same rate: 10 + *s*·*i* + 34*o* + 75 bytes for *i* inputs of the size *s* above and *o* P2PKH outputs, computed at commitment from the coins actually locked. Inputs beyond the first are the dealer's cost, since the dealer chooses them. A payout locks whole confirmed coins in order, at most 200, until they cover the net and the actual fee and leave either no change or change of at least `minOutput`; if no such selection exists, refund. The pair's reserve gives up the net plus the actual fee. Because each charge depends only on published values, a wallet knows the exact net before sending. Because the customer pays, a payment cannot make the dealer pay a fee to the miner that includes it.

### Published asset limits

`data.params.limits` holds exactly one object per asset in the pinned pair, each with exactly these fields as decimal strings. Reject duplicate keys, missing or extra assets or fields, signs, leading zeros other than "0", fractions, exponents and values outside the asset's range. Select a field by the chain it governs: `feeRate` and `minOutput` by the chain a transfer is sent on (the input asset for a refund, the output asset for a payout), `exposureBps` by output asset. Every value is part of the service revision in effect at the deposit's inclusion; a later update never changes a pending order. There is no minimum or maximum input: a payment whose payout would be below `minOutput` is refunded, and the exposure share caps every payout. An unavailable or ambiguous schedule cannot authorize a refund deduction or forfeiture.

| Field | Meaning | Trial value |
|---|---|---|
| `confirmations` | Required depth before a payment is eligible | FCH 30, BCH 10, DOGE 30 |
| `feeRate` | Network fee in base units per byte, at least 1. See [network fees](#network-fees). | FCH and BCH 1, DOGE 2,000 |
| `minOutput` | Smallest output the dealer sends, at least 1: the chain's relay minimum for a P2PKH output | FCH and BCH 546, DOGE 1,000,001 |
| `exposureBps` | Share of the asset's confirmed reserve, in basis points (1 to 10,000), that outstanding deliveries may reach | 2000 (20%) |

The exposure limit for an output asset is `floor(reserve × exposureBps / 10000)`, where the reserve is that asset's confirmed dealer plus vault balance (see [reserves](#public-reserves)). A single payout above the limit is refunded; while outstanding deliveries fill it, the head of the queue waits. To bound exposure further as reserves grow, publish a lower share. A wallet computes the limit from the public reserves before sending and warns when the expected payout alone would exceed it. The reserves it sees may be minutes old and the price moves with each trade, so it treats payouts near the limit as uncertain. With the trial reserves of 100,000 FCH and 0.5 BCH, the limits are 20,000 FCH and 0.1 BCH: a payment of about 25% of the input reserve.

Fictional FCH/BCH fragment with the trial values:

```json
{"limits":{
  "FCH":{"confirmations":"30","feeRate":"1","minOutput":"546","exposureBps":"2000"},
  "BCH":{"confirmations":"10","feeRate":"1","minOutput":"546","exposureBps":"2000"}}}
```

And for FCH/DOGE:

```json
{"limits":{
  "FCH":{"confirmations":"30","feeRate":"1","minOutput":"546","exposureBps":"2000"},
  "DOGE":{"confirmations":"30","feeRate":"2000","minOutput":"1000001","exposureBps":"2000"}}}
```

DOGE's `minOutput` is one unit above 0.01 DOGE, the amount below which its nodes ask for an extra fee.

DOGE nodes have no limit on how many blocks a reorganization may replace, while FCH nodes stop at 30 and BCH nodes at 10. A DOGE depth therefore gives a probability, not a limit. Review it, and the exposure share, as the reserves grow.

### One operating key per pair

Use one dealer key for both sides of the pair. Derive the FID and supported receiving and spending addresses from that key. Verify the FID against the service. Use separate keys for different pairs, including reverse duplicates, and preserve retired address history. The owner key stays separate.

### Public vault key

Derive both vault destinations from one separate offline key per pair. No FEIP6 master declaration for the vault. Verify control and pin destinations before enabling sweeps. Every confirmed net external credit of a pair asset to the vault increases the corresponding reserve immediately and exactly once. Owner funding and third-party donations have identical pricing effects. Exclude sweeps, refills, change and duplicates. A donation creates no trade, fee, LP share, withdrawal right or protocol refund. Label the vault and warn users before sending. See [transfer classification](../VAULT_REVIEW.md#transfer-classification).

### Resolving the protocol

Resolve `No1_NrC7` to its FEIP3 namer FID. Verify the FEIP11 NID of the exact name and namer, its active status and `oid`. Require the DID of the exact released protocol file, computed as lowercase hex of SHA256(SHA256(file bytes)) using binary inner bytes. Check against the supported file and the service's `params.protocolDids`. Do the same for `SWAP_HALL@No1_NrC7` and the hall's `params.protocolDids`. FEIP1 PIDs serve a different purpose. Preserve original records across upgrades. Legacy `SWAP@No1_NrC7` stays a separate protocol.

### Direct payment

1. An external transfer of either supported pair asset to the corresponding dealer address is a swap request. No order negotiation, customer FID, payment commitment, memo, account at the hall or notification is required. Use the other asset as output. Exclude change, internal transfers, known settlements and unrelated assets first. A payment from the owner to the dealer also requests a swap.
2. The wallet broadcasts normally. It may notify SwapHall of the chain and transaction ID. The dealer gets each order through the hall's durable scan feed. A notice cannot select the recipient, priority, price or fee.
3. The dealer independently checks inclusion, confirmations, canonical block hash, actual amount, payer, recipient and available liquidity before deciding. Require two independent sources. Hold conflicting evidence and unsupported transfers for recovery. Never settle on an unverified push.
4. Process both directions on one durable pair sequence. Apply the published AMM to the preceding amounts under the [pricing proposal](#execution-price). Check [availability and delivery capacity](#availability-and-delivery-capacity). Secure spendable funds and lock inputs or nonce for a payout before committing it. Persist the locks, references, service revision, checkpoints, decision, pricing amounts, fee allocation and outgoing obligation together before signing.
5. For a refund keep the obligation pending until the return funds and network costs are available. Lock the required inputs or nonce before signing. Include the [settlement reference](#settlement-reference) in the signed transaction. The dealer phone signs ordinary payments. The owner signs [refunds from Recovery](#recovery) offline. Save the transaction bytes and expected hash before sending them to the assigned hall. The hall relays and verifies inclusion. Confirm the actual output independently before closing the swap.
6. On lost responses reconcile the original transaction before retrying its identical bytes. A timeout cannot authorize a fresh payment or refund. Keep pending obligations across restarts, key changes and hall outages.

### Payment identity and recipient

The V1 destination is derived from one verified key selected by the rules below. Publish the exact mapping per network and script. Never accept a destination from a transaction reporter. Verify both amount and destination independently.

| Input | Stable identity and checks |
|---|---|
| FCH, BCH, BTC, DOGE | Network, transaction ID and exact dealer output index. On DOGE the ID is the one of the payment's [first inclusion](#one-payment-under-several-transaction-ids). Verify previous outputs, signatures, dealer amount and script. Use the [first input rule](#first-input-rule) even when later inputs have other keys. |
| Native ETH | Chain ID and transaction hash for a successful direct payment to the dealer. Recover the transaction signing key and check its sender. |
| Ethereum USDT or USDC | Chain ID, transaction hash, pinned contract and one successful direct transfer to the dealer. Match the actual sender, amount and [token event](https://eips.ethereum.org/EIPS/eip-20). Record block and log position as evidence. A changed log index on re-inclusion cannot create another order. |

For the first trial require a single unambiguous dealer credit per transaction. Reconcile batched payments, conflicting replacements and multiple events before any payout. Deduplicate every event across scans, hints, restarts and hall migrations. Delivery, refund and dust forfeiture are mutually exclusive outcomes for a deposit.

For ETH, USDT and USDC on Ethereum, a supported direct transfer from an externally owned account can pay back to the same account. For a cross-network pair, derive the destination from the verified key using the published output script and network rules. A sending wallet can use different keys per network under [BIP44](https://bips.dev/44/). A visible sender does not prove the customer controls the corresponding payout address. An exchange may spend from its own key. MyCoins should display and verify access to the derived destination before sending. Public instructions must warn about unsupported wallets. Do not promise compatibility with every wallet.

### One payment under several transaction IDs

A DOGE signature can be altered without its key, and a miner may include the altered copy. The coins, outputs and amounts stay the same, but the transaction ID changes. FCH and BCH Schnorr signatures don't allow this.

On DOGE, two transactions that spend the same coins in the same order and have the same outputs, in the same order, are **the same payment**. Compare each spent coin's transaction ID and index, and each output's amount and script. The rule applies only when two independent sources agree on the mined transaction and its bytes hash to its ID.

- **A deposit** keeps the order ID of its first inclusion. If a reorganization removes it and it is mined again under another ID, it is the same order, with the same terms and the same settlement reference. Its coin is spent under the new ID.
- **A payout, refund, transfer or [fee payment](#fee-payments)** is the dealer's own if it is the same payment as a signed one. The dealer looks for it by the coins it spends, not only by its ID. Its change is held under the ID that was mined.
- **A transaction that spends the same coins but pays differently** is another payment. The rules for [reorganizations](#reorganizations-and-frozen-pairs) apply.
- **A changed coin that a signed payout already spends** makes that payout invalid. The dealer stops for the owner's review.

The signature on DOGE doesn't cover the amounts of the coins it spends. Before signing, take each amount from the coin's own transaction bytes, checked against its ID.

A wallet computes the [settlement reference](#settlement-reference) from the ID it sent, and from each ID it has seen the payment mined under. Someone who knows only a later ID can't compute it, and reports the settlement as not found, never as failed.

### First input rule

For a supported external UTXO payment, the public key that spends input zero of the final on-chain transaction designates the recipient of the entire net payout or refund. One dealer credit creates one affair. No allocation by input amount, change ownership or number of keys. No extra wallet field. The input selects the recipient. The dealer output index still identifies the deposit.

1. Read `vin[0]` in serialized order. Resolve the exact previous output it spends, including its actual output index. Verify the public key and signature against that output. Never sort inputs, trust an API's sender list or skip an unsupported first input.
2. For the trial, accept supported single-key spends with signatures on every input committing to the ordered input references and all outputs. Require the chain's ordinary `SIGHASH_ALL` form without `ANYONECANPAY`, with the fork flag on FCH and BCH and without one on DOGE. See [input ordering](https://bips.dev/69/), [Bitcoin witness signing](https://bips.dev/143/) and [BCH signing](https://github.com/bitcoincashorg/bitcoincash.org/blob/master/spec/replay-protected-sighash.md). Verify each chain's supported script forms before activation.
3. Derive the payout destination on the other network from the verified public key. For a refund, return to the original supported locking script spent by input zero. Retain the same recipient rule through retries and downtime. If the key or signature coverage cannot be verified, follow [recovery](#recovery).

Example with a 70 FCH dealer output funded by A and B. With inputs [A, B], the entire BCH payout goes to A's derived address or the net FCH refund goes to A's original address. A separately signed transaction ordered [B, A] designates B. Both cases need only one settlement reference per deposit.

MyCoins should finalize coin selection and ordering before showing the payout and refund addresses. Verify the wallet can spend both. Recheck the final transaction before broadcast and require a fresh review if a rebuild changes the recipient. An exchange or collaborative wallet may put someone else's key first. Signatures establish transaction authorization but cannot prove that each contributor understood the swap rule. Warn users before sending.

### Wallet status from public chains

V1 requires a compatible third-party wallet to determine settlement using only canonical blockchain data. No MyCoins storage, hall history, quote, dealer API, notification or private receipt is required. The hall remains mandatory for dealer operations. Ordinary wallets can still send without implementing this reader.

1. Starting with the input network, transaction ID and dealer credit, resolve the unique historical FEIP5 service on Freecash by matching its derived dealer address and input asset. A payment up to a service's [start heights](#start-heights) is not a swap under that service. Verify the [applicable revision](#service-updates), pair, dealer key, asset definitions and published confirmation policies. Use the historical registration even after replacement or delisting. Require a unique mapping. Never pick the newest service when records conflict.
2. Verify the deposit and its current canonical depth. Derive expected destinations under the [input rules](#payment-identity-and-recipient) wherever possible. Compute the `pay`, `hold` and `refund` references locally from the same original order ID. Resolve the historical dealer and Recovery keys from the service revision at deposit inclusion.
3. Scan the dealer on the output network for a payout. On the input network scan the dealer for a direct refund or transfer to Recovery and the registered Recovery address for an owner's refund. Include historical spends, full signed transactions and relevant token receipts. Check both networks for competing outcomes. A hint can narrow a search but cannot prove completeness.
4. Verify the reference, authorized signer for that action, network, actual asset or contract, recipient, successful positive transfer, canonical inclusion and confirmation depth. For the Recovery path require both links described in [Recovery](#recovery). A refund must equal the original confirmed input less the original [refund fee](#network-fees). Report the actual amount and transaction ID. Ignore spoofed senders, reverted transfers and unrelated tokens as settlement evidence. Flag an authorized transfer with a wrong amount or a provably wrong destination as disputed.

| Observed evidence | Wallet status |
|---|---|
| No canonical input found with complete coverage | Deposit not observed |
| Valid input included below the required depth | Deposit confirming |
| Confirmed input below the published [dust cutoff](#refunds-and-dust), with the dealer's dust decision at its ordered position and no conflicting settlement | Dust forfeited, show amount retained and policy revision |
| Confirmed input without a provable dust outcome, Recovery transfer or matching settlement in complete scans through the displayed tips | Awaiting settlement |
| Dealer transfer to the historical Recovery address included below the required depth | Transfer to Recovery confirming |
| Confirmed dealer transfer to Recovery with no subsequent refund found in complete scans | In Recovery, customer still owed |
| Linked refund from Recovery with an independently unverifiable customer destination | Refund transfer observed, recipient unverified. Show the transfer without marking the order refunded. |
| One matching transfer included below the required depth | Payout confirming or refund confirming |
| Confirmed input and exactly one verified, confirmed customer settlement | Paid or refunded, with amount and transaction reference. For a refund through Recovery show both transaction IDs. |
| Missing chain coverage, unsupported proof or incomplete registration | Unverified |
| Conflicting valid settlements, inconsistent dealer evidence or a previously verified payment removed by a fork | Disputed until the dealer [settles the loss](#reorganizations-and-frozen-pairs), reconcile the affected chains |

Present gaps and conflicts before any definitive status. Re-evaluate on a reorg. Never infer failure from elapsed time or issue another transfer on the strength of a missing result. An observed on-chain payout proves the amount transferred. Correct AMM pricing is a separate audit. The chains alone do not establish that a dealer has read a deposit, started processing, paused for review or signed unbroadcast bytes.

### Settlement reference

**Proposed encoding for qualification.** The original order ID is `dealerSid|asset|txid|selector`, derived from the customer's payment. Every payout, transfer into Recovery and refund must carry the corresponding order reference in the signed transaction itself. The owner uses the same order ID on a Recovery refund as on a direct refund. Never substitute the transaction ID of the transfer into Recovery. Normal wallet deposits need no metadata.

Compute a 32-byte reference as one SHA-256 hash of the following ASCII string, with literal vertical bars, no spaces and no final newline.

    MySwap/1|dealerSid|asset|txid|selector|action

- Substitute the published dealer SID and input transaction ID as 64 lowercase hexadecimal characters each in ordinary display order, without a prefix or byte reversal.
- Use the exact uppercase input asset code in the pinned V1 mainnet pair. FCH, BCH, BTC and DOGE use the zero-based dealer output index in unsigned decimal without leading zeros. ETH, USDT and USDC use the literal hyphen `-` for the single qualifying direct transfer per transaction. A block-global log index is evidence, never a new identity after re-inclusion. Require a new encoding for additional networks or ambiguous multi-credit transactions.
- Use `pay` for the dealer's payout, `hold` for the dealer's transfer to Recovery, and `refund` for the return of the original asset by the dealer or Recovery. These actions use the same order ID. The digest binds the action to the ID. A wallet starting with the deposit can recompute it. The digest alone cannot be decoded into a deposit ID.
- Only `pay` and `refund` settle an order. A direct refund and a Recovery refund use exactly the same `refund` digest and compete for the same single settlement. A `hold` never counts as a refund. Donations, sweeps and refills carry none of these markers. A [fee payment](#fee-payments) carries a reference of its own, which settles no order.

| Settlement network | Proposed location of the reference |
|---|---|
| FCH, BCH, BTC, DOGE | One zero-value output whose script is OP_RETURN pushing the digest's 64 lowercase hex characters as text: script bytes `6a40` followed by the ASCII bytes of the hex (75 bytes as an output). Text, because Safe writes a transaction's OP_RETURN as the bytes of the text it is given. Refuse any other encoding of the same digest, including the raw 32 bytes, uppercase hex or a non-minimal push. Require one intended payment, only verified change to the signer, and signatures from the authorized key covering all outputs. |
| Ethereum mainnet ETH, USDT, USDC | Trial a signed type-2 transaction with exactly one access-list entry at the transaction's `to` address and the digest as its only storage key. For ETH verify the native value and receiver. For tokens leave ordinary transfer calldata unchanged and verify the approved contract, recipient and matching successful transfer log. |

The Ethereum encoding is a MySwap proposal. [EIP-1559](https://eips.ethereum.org/EIPS/eip-1559) signs the access list and [EIP-2930](https://eips.ethereum.org/EIPS/eip-2930) defines its format and charges. These standards do not define swap references. Budget 2,400 + 1,900 intrinsic gas for one entry and one key and measure actual execution costs. A transfer summary may omit this field. Test signing, relay policies, full transaction retrieval, receipt decoding and independent wallet verification on every supported route. Reject unsupported routes before enabling funds. No fallback to heuristic matching.

See [fictional reference vectors](wallet-status-vectors.json). They test the encoding only. Public linkage between the input and settlement reduces cross-chain privacy.

### Public reserves

For each pair asset the reserve equals the confirmed dealer balance plus the confirmed vault balance at the same block on that network. Include accrued fees while held and reflect the actual debit when [fees are paid](#fee-payments). Internal bookkeeping cannot change this sum. Show each network's height and hash. A wallet needs no history to calculate the sum once the service addresses and assets are verified.

Show any observed unconfirmed movements and warn on incomplete coverage. Pending transaction data can miss confirmed deposits awaiting action and unbroadcast settlements. Treat the balance-based quote as indicative. See [public reserve verification](../VAULT_REVIEW.md#public-reserves).

### Execution price

Use integer base units and the [fee and rounding rules](../ECONOMICS.md#fee-rule). Ordinary payments carry no customer conditions. Execute at the price calculated from the applicable reserve state. MyCoins must warn before sending that the actual receipt may be lower than the estimate. Positive spendable output and safe settlement checks still apply.

On a supported route the customer may include signed [payment conditions](../ORDERING_REVIEW.md#customer-payment) in the original payment. Both `minOut` and `deadline` are optional and may be combined. Before committing, require the net output after all deductions to meet or exceed any `minOut` and apply the [decision cutoff](#availability-and-delivery-capacity). A lower net amount requires a refund for a verified, uncommitted order. A notification cannot change either condition. Route malformed recognized instructions to Recovery. The wire format remains under review.

The dealer makes no additional FCH statement. A later inclusion time can affect [public performance figures](../ORDERING_REVIEW.md#on-time-payout-rate) but cannot cancel a committed payout or authorize a refund.

**Proposed processing rule.** Use the amounts immediately preceding the order in the [execution sequence](../VAULT_REVIEW.md#pricing-while-orders-are-pending). Price the current swap with its fee-adjusted input. Include the full accepted input for later trades and deduct the gross payout exactly once. A deposit already in the observed balance cannot be added again. Keep pending refunds and unresolved customer funds protected. Reconcile confirmed movements including fee payments before advancing over them.

No external market price enters the calculation. Show the public balances, exact pre-trade amounts and execution position in the existing hall history. A notification, a higher fee or a shorter deadline never advances the queue.

### Availability and delivery capacity

Commit only when confirmed, unlocked dealer funds cover the gross payout, including network costs, after fee obligations. At the head of the queue, if those funds fall short, also calculate capacity after pending change. Add only change in the output asset from the dealer's own relayed payouts to confirmed unlocked funds and deduct fee obligations once. Exclude unknown relay outcomes and anticipated vault refills.

- If this covers the gross payout, keep the order in `WAIT` without changing pricing balances, fixing a price, locking inputs or advancing later orders. When sufficient change confirms by the inclusive cutoff, recheck the price and all conditions and commit with confirmed inputs. If the cutoff passes first, refund once.
- If verified capacity still falls short, immediately apply the [refund rule](#refunds-and-dust) and notify the owner. Never wait for a vault refill, reduce a payout or reopen a refund.
- Missing evidence or an unknown relay outcome requires reconciliation before any decision. See the [worked capacity examples](../PLAN.md#first-offline-milestone).

The dealer publishes a maximum execution delay. It also covers payments without wallet instructions. During an outage remove readiness, preserve the queue and backfill missing history on recovery. Refund expired uncommitted payments once the evidence is complete. Do not restart the clock when the phone reconnects.

**Proposed timing.** The last permitted decision second is the block time at the required input confirmation plus `maxExecutionDelaySec`, or the customer's earlier deadline. Use the terms applicable to that payment. An uncommitted order can execute at the cutoff if all other checks pass. One second later it requires a refund. A service stop or closure prevents new commitments pending review of affected deposits.

A committed payout remains owed through downtime, insufficient funds and deadline expiry. Check the durable decision, locks, signed bytes and settlement history before any refund. An uncertain signature, lost relay response, incomplete history or conflicting evidence requires reconciliation. A late payout cannot authorize a second payment.

### Proposed execution order

For each scheduled scan record the prior and current tip height and hash per network. Verify complete coverage and canonical continuity. Include every unique event whose eligibility height (inclusion height + required confirmations − 1) falls after the previous tip and at or before the current tip. A freshly verified unchanged tip is valid. Missing pages, stale evidence or a fork require reconciliation before further signing.

Preserve eligibility height, inclusion height, transaction index and event position within each chain. For two networks compare only the next event of each queue by its eligibility block timestamp. Take the earlier one. Resolve equal times in the fixed order FCH, BCH, BTC, DOGE, Ethereum. Drain the remaining queue. One-network pairs use just the chain order. Persist the complete sequence before applying decisions. Update reserves for owner funding, withdrawals, donations and [fee payments](#fee-payments) at their respective positions.

Each completed decision is final for ordering. A later scan may contain a newly eligible event with an older timestamp. Append it without changing past payouts. An event missing from a scan where it was already eligible is a gap. Pause and reconcile. See the [ordering proposal and worked example](../ORDERING_REVIEW.md#proposed-order-for-a-bidirectional-pair).

### Reorganizations and frozen pairs

A reorganization replaces recent blocks. Match every deposit by its transaction ID and output, never by its block. The rules below apply only when two independent sources agree on the new chain. While they disagree, the dealer waits.

**A deposit mined again in another block** keeps its order, its original terms and any payment already made for it. It never makes a second order. On DOGE this includes the [same payment under another ID](#one-payment-under-several-transaction-ids).

**A payout that left the chain while its coins stand** is still owed. Send the same signed transaction again. Never replace it because time has passed.

**A deposit that left the chain** is not owed. The dealer stops: it prices nothing and signs nothing until the owner decides. What the owner decides depends on what was done for it.

| The lost deposit | Effect |
|---|---|
| Was paid for, or entered the reserve as dust or a vault credit | The dealer's loss, never a customer claim. The owner writes it down or fills the gap. |
| Was not yet priced, or its refund or transfer to Recovery spends the deposit itself | Nothing is lost. It leaves the public reserve and is set aside. If it is mined again, its order goes on with the same terms and, once signed, the same transaction. |
| Its payout has not confirmed yet | Wait for that payout first. The payout stands. |

- **Write down.** The amount leaves the public and pricing reserves, and the swap and hall fees of that order are no longer earned. Later prices follow the smaller reserve.
- **Fill the gap.** The loss is written down, and the owner sends at least the missing amount in the same asset to the vault address as a new payment. It needs the full swap confirmations. It enters the pricing reserve before any waiting order is priced. A payment that is already in the reserves can't be used.

**Restart.** The dealer restarts after the owner's explicit decision and a wait of half the asset's published `confirmations`, rounded up and at least 1. Count new blocks from the tip at which both sources first showed exactly these losses. Start again if the losses change or that tip is replaced.

The **protection depth** is 30 blocks on FCH, 10 on BCH and 120 on DOGE, or `confirmations` if larger. The dealer reads each chain back at least that far.

#### Signing a cancelled payout again

A payout for one order can spend a deposit from another order that a reorganization then removes. The payout is cancelled, because it can't confirm while that deposit is missing. It is **not** void: if the deposit is mined again, the old payout can confirm too. A wait alone never prevents this. The order is still owed, and its two payouts must never both confirm. Sign the new one, with the same amount and settlement reference, only in one of these cases:

| The cancelled payout | Rule |
|---|---|
| Spends another coin that still exists | The new payout spends at least one such coin too. The chain then accepts only one of the two. No wait beyond the restart. |
| Has no such coin | Wait until the lost deposit can't return: another transaction has spent one of the deposit's own inputs and has 30 confirmations on FCH or DOGE, 10 on BCH, or `confirmations` if larger. Then sign from any coins. |

Until one of them holds, the order waits and other orders go on. If the deposit is mined again, the old payout goes on, and nothing new is signed. If the old payout confirms after a new one was signed, the dealer stops for review and pays nothing more for that order.

A payout cancelled because the owner spent its coins themselves is signed again once that spend has the protection depth.

**A written-down deposit that returns** was already paid for, so nothing more is owed for it. Once it has the protection depth, hold it outside the pricing reserve until the owner adds it. Then the amount and its fees enter the reserves again. The owner of a gap that was filled may first withdraw the same amount from the vault.

A frozen pair is one that these rules can't settle: conflicting dealer evidence, a lost deposit that a confirmed payout already spent, or a decision the owner does not make. The dealer prices nothing and creates no new payout. The owner reconciles the affected orders by hand and settles each with its ordinary settlement reference.

A frozen pair that is not resumed within 259,200 seconds (3 days) of the freeze closes. The dealer closes or deactivates its service, keeps watching its addresses, settles commitments made before the freeze, and refunds each canonical deposit that was never priced under the terms in effect at its inclusion, minus the refund fee. Each refund still requires independently verified evidence and no competing signature: elapsed time alone never authorizes a payment. A deposit that is not on the canonical chain is not owed. Wallets should tell customers that a payment to a frozen pair may wait up to this deadline.

### Recovery

Ordinary payments need no prior order or notification. Under the [first input rule](#first-input-rule), different funding keys alone never trigger recovery. An unsupported first input, such as a script requiring several keys without one designated public key, still needs review. Never redirect funds to a later input.

Prefer a direct dealer refund when the return destination is known and the transaction can be sent promptly. For delayed returns, use one dedicated Recovery key per pair, distinct from the dealer, vault and owner's personal key. Publish `recoveryPubkey` under FEIP5 before use. Derive both Recovery addresses using the pair's published network rules. The owner keeps the private key offline. Preserve the key and service history for unresolved orders across updates and retirement.

| Movement on the original input network | Required signer and destination | Order reference | Effect |
|---|---|---|---|
| Dealer → Recovery | Dealer signs to the Recovery address pinned at deposit inclusion | `hold` | Move custody. Keep the refund obligation open. |
| Recovery → customer | Owner signs with that Recovery key to the verified return destination | `refund` | Settle once after independent verification and confirmation. |

1. Lock the original deposit against a competing payout, direct refund, forfeiture or second transfer. Check earlier signatures, relay attempts and both settlement chains. Follow the [confirmation and timing rules](../VAULT_REVIEW.md#recovery-address). Exclude the amount owed from other orders' pricing and spending. Reconcile gaps before signing.
2. Verify a confirmed dealer-signed `hold` for this order in the original asset to the registered Recovery address. Keep the deposit and transfer IDs distinct. An unsolicited credit, a transfer to the owner's personal address or a copied reference cannot establish this path. The confirmed move leaves the public reserve. The customer's claim remains open.
3. Before signing, the owner checks the original deposit, the confirmed transfer, the historical terms, the customer's authority and return destination, and any outstanding signatures or previous settlement. Attach the original order's `refund` reference and return the original amount minus one fixed `refundFee`. The operator covers the extra transfer cost. Persist the signed transaction and expected ID before relay through SwapHall. Never export the Recovery private key to the phone or hall.
4. A wallet verifies the authorized Recovery sender and the actual transfer to the expected customer in the original asset, including the exact token contract. Require the `hold` to precede the refund in canonical chain order. Missing evidence leaves the result unverified. A competing payout, direct refund, duplicate settlement or a removed previously verified link is disputed. Reconcile before any further signing.

If the original transaction gives no independently verifiable return destination, show the linked transfer and its destination with **recipient unverified**. The order ID links the transaction to the deposit. It cannot prove that an alternative address belongs to the customer. A public proof for alternative destinations remains open. An unmatched or incorrectly tagged Recovery debit requires reconciliation before further signing even when the wallet still shows **In Recovery**. See the [wallet cases](recovery-vectors.json).

### Refunds and dust

For every refund the customer pays the network charge once. No swap or hall fee applies. Use the [refund rule](../ECONOMICS.md#refunds-and-dust) in the input asset. Decide each payment in this order. First try the swap under every check of the [execution order](#proposed-execution-order) and [delivery capacity](#availability-and-delivery-capacity). If it cannot be swapped, refund it. Only if the refund, the payment minus its [refund fee](#network-fees), would also be below the input chain's `minOutput` is the payment dust: forfeit the whole payment and release it for pricing at its ordered position. The public reserve already includes the deposit. No outgoing transaction exists and no fee is earned. Never apply this rule to a vault credit or a deposit whose status is uncertain.

A payment below the dust cutoff, `feeRate` × the refund size + `minOutput` in the input asset (at the trial values 806 units on FCH and BCH, and 1,534,001 on DOGE), is therefore swapped when its payout reaches the output chain's `minOutput`, and forfeited otherwise. A payment at or above the cutoff that cannot be swapped is refunded. Use the [applicable revision](#service-updates) for every check. Wallets must show these terms before sending and must never infer forfeiture from silence. Missing or conflicting evidence requires reconciliation.

Persist the deposit identity, policy revision, amount, reason, sequence and release for pricing atomically. Replays cannot add the credit twice or create a later payment. A conflicting payout or refund is disputed. Reconcile an orphaned deposit with an explicit reversal. A remainder below `minOutput` is dust, never an amount owed.

### Fee payments

Each completed swap earns two fees in its input asset: `swapFee` for the owner of the dealer and `hallFee` for the hall. Both stay in the dealer's reserve until they are paid. The dealer pays the hall on its own, without an invoice. Anyone can compute the debt and the payments from the public chains.

These rules apply while the dealer's service lists this document, and toward a hall whose service lists [FBSP2V6](FBSP2V6_SwapHall.md). If that hall publishes no `feeMinimums`, only the swap owner can be paid. Through any other hall nothing is paid. Unpaid fees stay on record. Fees from before the dealer listed this document count from its first swap.

#### What is owed

| Term | Meaning |
|---|---|
| **Earned** | For a completed swap, `floor(input × rate / 10000)` at the rates of the [applicable revision](#service-updates). Refunds, dust and donations earn nothing. An order whose deposit is no longer in the chain earns nothing. |
| **Payable** | Earned, and the payout has its published `confirmations` and the deposit has the [protection depth](#reorganizations-and-frozen-pairs). Payments already made are subtracted. |

- **Per asset and per hall.** A hall fee belongs to the hall named by `swapHallId` in the order's applicable revision. It is never paid to a later hall.
- **The swap owner bears the network fees** of every fee payment. They are subtracted from what the swap owner earned in that asset.
- **Negative balances.** If a reorganization removes a deposit after its fee was paid, the balance falls and can become negative. Later fees make up for it. Nobody sends anything back.

#### When the hall is paid

The **minimum that counts** in an asset is the larger of:

- the hall's published `feeMinimums` for the asset;
- 100 × `feeRate` × the [payout size](#network-fees): 29,400 units on FCH and BCH and 60,200,000 on DOGE at the trial rates. The network fee of a simple payment is then at most 1%.

A hall that publishes no minimum for an asset collects no fee in it for now, and the debt stays on record. Once the payable amount reaches the minimum that counts, the fee is **due**. The due time is the timestamp of the block that made it so. The dealer pays within 259,200 seconds (3 days) of it. That time doesn't run while the hall isn't serving the pair, or while the pair is frozen or settling a loss.

The dealer pays only when:

1. its complete, verified round finds no order open or waiting, and no other fee payment unconfirmed;
2. the pair isn't paused, frozen or settling a loss;
3. confirmed, unlocked dealer coins cover the payment. Vault coins are never used.

An unconfirmed fee payment doesn't stop new orders. They can't use its coins or its change.

#### Where it is paid

- **The hall** is paid at the address of its service's `dealer`, the key the hall runs under. On FCH, BCH and DOGE the address follows from that key. The `feeDestinations` a hall published earlier don't count.
- **The swap owner** is paid at `feeDestinations` in the dealer's own service. Without an entry for the asset, it is the address derived from the service owner's FID. It must differ from the dealer, vault and Recovery addresses.
- **Changes wait.** A change of the hall's `dealer` or `feeMinimums`, or of the dealer's `feeDestinations`, counts once the block with the update is 1,440 FCH blocks (about a day) below the tip. Until then the earlier values apply. A payment to an address that applied at any time in the 1,440 FCH blocks before its inclusion is valid. The dealer app tells its owner about a change as soon as both FCH sources show it.

#### The transaction

One transaction per asset, signed by the dealer key as a payout is, with these outputs in this order:

| Output | Content |
|---|---|
| Hall | At least the minimum that counts, and not more than the payable amount |
| Swap owner, optional | Not more than the owner's payable amount after this transaction's network fee, and at least `minOutput` |
| Change, if any | To the dealer, at least `minOutput` |
| Reference | The digest below, in the [settlement reference](#settlement-reference)'s encoding |

The hall's and the owner's outputs stay separate even if both have the same address. The network fee is `feeRate` × the transaction's size, as for a payout.

The digest is SHA-256 of this ASCII string:

    MySwap/1|dealerSid|asset|hallSid|number|fee

`hallSid` is 64 lowercase hexadecimal characters. `number` counts the dealer's fee payments to this hall in this asset from 1, in decimal without leading zeros. A reader who knows the last number can compute the next digest and look for it. The actions `fee` and `ownerfee` occur in no order, so these digests never equal a settlement reference.

**The swap owner alone.** The owner may be paid without the hall, for example at a minimum of their own. The transaction has no hall output. Its digest uses the dealer's own SID in place of `hallSid`, the action `ownerfee` and a count of its own:

    MySwap/1|dealerSid|asset|dealerSid|number|ownerfee

The owner's choice, with the hall, alone or not at all, is private. The hall never waits for it. See [the test vectors](fee-vectors.json).

#### Sending and correcting

- The dealer saves the signed bytes before it sends them through the hall, and after an unknown outcome sends only the same bytes.
- One number is paid once. If a fee payment leaves the chain, the same bytes are sent again. If one of its coins is gone for good, a new payment with the same number is signed only under the rules for [a cancelled payout](#signing-a-cancelled-payout-again).
- On DOGE, a fee payment mined under another ID is [the same payment](#one-payment-under-several-transaction-ids).
- What counts is what was really paid. A payment that is too small leaves the rest owed. One that is too large is subtracted from later fees.

**In the reserves.** A fee payment leaves the public and pricing reserves at its own position in the [execution order](#proposed-execution-order), once it has the asset's published `confirmations`, as an owner's withdrawal does. Its amount is everything that left the dealer address: the outputs to the hall and the owner, and the network fee. Prices before that position still include it.

#### If the hall isn't paid

A fee that is unpaid at the end of the 3 days is **overdue**. The hall then stops offering the dealer for new swaps, and nothing else. It keeps relaying every payout and refund, also for payments made after the dealer was taken off the list. An overdue fee never justifies holding, changing or refunding a customer's order.

**Changing or leaving a hall.** Once the last order under the old hall is payable or refunded, the dealer pays what is payable without waiting for `feeMinimums`, if it reaches the second limit above and `minOutput`. A smaller rest is no longer owed.

## Example

A compatible wallet sends 1,000 FCH directly to the FCH address of an FCH/BCH dealer. The hall finds the confirmed output without a hint. The dealer identifies the payer key, checks independent evidence, calculates the net BCH payment, signs it and submits it through the hall. A later report of the FCH transaction returns the existing result.

**A fee payment.** The dealer charges 20 basis points for its owner and 5 for the hall, which publishes a minimum of 10 FCH. Twenty payments of 1,000 FCH each earn 40 FCH for the owner and 10 FCH for the hall. When the twentieth is payable and no order is open, the dealer spends one coin in a transaction with four outputs: 10 FCH to the hall, 39.99999672 FCH to the owner, the change and the reference. It is 328 bytes and costs 328 units, taken from the owner's part. The reserve falls by 50 FCH at the payment's position.

## Security considerations

The dealer controls the funds until payout. Identity, a whitelist and a successful history cannot guarantee settlement. Phone compromise, chain reorganizations, hall outages, inaccessible cross-chain keys and changing execution prices remain risks. A paused address can still receive money. Preserve its recovery history.

- **Fee payments and the price:** paying out fees from one side of the pair moves the price. At a reserve of 25,000 FCH, 50 FCH move it by about 0.2%. Small regular payments are better than rare large ones. The app should warn before its owner's own payment moves the price by more than 1%.
- **A stolen hall owner key** can name another `dealer` for the hall. The day's wait and the alert give the swap owner time to stop fee payments.
- **A stolen dealer key** can spend the dealer's coins directly. The fee rules don't add to that, and a payment above the public debt is visible to everyone.

## Versioning

| Date | Change |
|---|---|
| 2026-12-17 | Direct-payment design supersedes the [negotiated-order draft](../archive/2026-12-16/protocols/FBSP1V1_SwapDealer.md). The number is provisional. |
| 2026-12-17 | Vault donations enter reserves on confirmation. Wallet settlement status must be recoverable from public chains alone. The carrier encoding remains a proposal. |
| 2026-12-17 | Customers cover refund network charges. Non-refundable dust enters the reserve once. |
| 2026-12-23 | Dust is any payment whose refund would fall below the relay minimum (546 on FCH and BCH). No refund amount is held as owed. |
| 2026-12-17 | Require a fixed on-chain refund fee per input asset below the minimum swap input. |
| 2026-12-17 | Allow on-chain updates under the existing service. Require an execution time limit and refunds for verified pre-commitment shortfalls. |
| 2026-12-17 | Use the service terms at payment inclusion without advance notice. Cross-chain timing remains a proposal. |
| 2026-12-17 | Use the verified first UTXO input for a single payout or refund across multiple funding keys. |
| 2026-12-17 | Define public reserves from confirmed dealer and vault balances. Show pending activity separately. Pricing while settlement is pending remains under review. |
| 2026-12-17 | Register the offline Recovery key and require the original order reference on owner refunds. Use a distinct `hold` reference for the transfer into Recovery. |
| 2026-12-21 | Clarify that customers may independently specify minimum net output and decision deadline. |
| 2026-12-22 | Wait through the decision cutoff for sufficient change from relayed payouts. Retain immediate refunds for vault-only shortfalls. |
| 2026-12-23 | Fix the payout network fee at commitment: a published rate per byte (1 on FCH and BCH) times the exact payout size. At most 20 inputs and no dust change. |
| 2026-12-23 | Publish per-asset limits with `feeRate`, `exposureBps` and `exposureCap`. Exposure limit = min(share of confirmed reserve, fixed cap). Trial depths FCH 30 (the 30-block reorganization limit) and BCH 10. |
| 2026-12-23 | Replace the per-byte charge with a fixed `payoutFee` (262 on FCH and BCH); the dealer pays the actual fee and may use up to 200 inputs. Drop `maxInput`, `maxNetworkFee`, `feeRate` and `exposureCap`: the published limits are `confirmations`, `minInput`, `payoutFee` and `exposureBps`. |
| 2026-12-23 | A frozen pair is reconciled by hand; unresolved after 3 days it closes, refunding never-priced canonical deposits minus the refund fee. |
| 2026-12-23 | The settlement reference is the digest's 64 lowercase hex characters as text (`6a40` + ASCII), the form Safe signs, instead of the raw 32 bytes; the output grows to 75 bytes and the trial `payoutFee` to 294 on FCH and BCH. Payout change must be at least the signer's minimum output (1,000 units on FCH, 546 on BCH). |
| 2026-12-23 | A fork deficit is the dealer's loss. Publish it per asset after the protection depth, then cover each missing input with a same-asset vault credit or write it down. |
| 2026-12-24 | The publication lists supported document DIDs in the array `params.protocolDids`, replacing `swapDealerDid`, as published for the pilot (dealer `2a3bc14e…af5a`). |
| 2026-12-24 | The signer's minimum output on FCH is 546, as on BCH: a 546-unit FCH output was relayed and mined (tx `1d3b5434…af59`, block 3,580,473). |
| 2026-12-24 | FBSP1V2. Drop `refundFee`, `minInput` and `payoutFee`. Each chain publishes `feeRate` and `minOutput`. The customer pays the fee of a one-input transaction at `feeRate`, reference included (260 bytes for a refund, 294 for a payout); the dealer pays for any further inputs. No minimum input: a payout below `minOutput` is refunded. Dust is a refund below `minOutput`. A refund spends only its deposit and has no change. Supersedes [FBSP1V1](FBSP1V1_SwapDealer.md). |
| 2026-12-25 | FBSP1V3. Dust is decided last: a payment is swapped if it can be, refunded if not, and forfeited only when its refund would also be below `minOutput`. A payment below the dust cutoff is swapped when its payout reaches `minOutput`. Supersedes [FBSP1V2](FBSP1V2_SwapDealer.md). |
| 2027-01-01 | FBSP1V6. The dealer pays the hall fee to the hall's `dealer` once it reaches the hall's published minimum, and the swap fee to its owner. Fee payments have a numbered reference of their own. `feeDestinations` replaces the proposed `feeThresholds`. Supersedes [FBSP1V5](FBSP1V5_SwapDealer.md). |
| 2026-12-29 | FBSP1V5. The pair can be FCH/DOGE: DOGE's input size, trial limits and protection depth, and one payment under several transaction IDs. A cancelled payout is signed again only with a coin the old one also spends, or once the lost deposit can't return. This corrects FBSP1V4, which let it be signed from any coins after a wait and could pay a customer twice. A service can publish `start`, the blocks after which payments are swaps. Supersedes [FBSP1V4](FBSP1V4_SwapDealer.md). |
| 2026-12-29 | FBSP1V4. The owner settles a reorganization's losses and restarts after half the swap confirmations, by writing the loss down or filling it with new vault money. A deposit mined again keeps its order; a written-down one is held outside the price until the owner adds it. A cancelled payout is signed again only after the full protection depth. The dealer no longer publishes the deficit separately: the chains show it. Supersedes [FBSP1V3](FBSP1V3_SwapDealer.md). |

## Related protocols

FBSP0V1, FEIP3, FEIP5V3, FEIP6V1, FEIP11V1, FVEP11 and [SwapHall](FBSP2V6_SwapHall.md).

## Reference implementation

Planned for MySwap and MyCoins. The existing simulator does not implement live settlement.
