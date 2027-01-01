# Protocol documents

Exact copies of the documents that published halls and dealers name in `params.protocolDids`. Each one's ID (DID) is the double SHA-256 of the file, so **never edit them**: a change of one byte gives another ID.

| Document | About | DID |
|---|---|---|
| [FBSP1V3](FBSP1V3_SwapDealer.md) | Swap dealers | `0f7de57eea08886f0b5e008158b6045b688e44876e8f189ee9f07ab71aead414` |
| [FBSP1V4](FBSP1V4_SwapDealer.md) | Swap dealers: losses from a reorganization | `150dc605f4ff661726ad89ca87b90b1660cba94b8d0bce02cffb2c628a31c4e7` |
| [FBSP1V5](FBSP1V5_SwapDealer.md) | Swap dealers: FCH/DOGE, start heights, and when a cancelled payout is signed again | `1e11f20604ca62e7e5690b3a7c58845d6f106921a4cdb66ce9d3f673f39e14b8` |
| [FBSP1V6](FBSP1V6_SwapDealer.md) | Swap dealers: paying the hall fee and the swap fee | `44e1c2221da760b4f85fd539fd8248a7500d0e868c73afaf8683085e269e8337` |
| [FBSP2V3](FBSP2V3_SwapHall.md) | Swap halls | `556ee1b94fcbedc3d1f9d11be34ced529710f8987f2eafc19707c07e3426982d` |
| [FBSP2V4](FBSP2V4_SwapHall.md) | Swap halls as FAPI services | `c2c5c98e1b979d526e0fd4cbcd0d8af13e43c4fde8f4f88f96cf35469e0b8a05` |
| [FBSP2V5](FBSP2V5_SwapHall.md) | Swap halls: more than one pair | `2ea542d807d35e560006b65117378beabc8230c35ae679457a0b41efe3a89f01` |
| [FBSP2V6](FBSP2V6_SwapHall.md) | Swap halls: what dealers owe and how it is paid | `ba3ba076a464c3b287984509c77e632a79adc69dedd290cea7a712caa260119b` |

To check a copy: `python3 -c "import hashlib,sys;print(hashlib.sha256(hashlib.sha256(open(sys.argv[1],'rb').read()).digest()).hexdigest())" FBSP2V4_SwapHall.md`

Some links in them lead to earlier versions and design notes that are not in this repository. The rules themselves are complete here. The test vectors they name that the hall uses are in [examples](../examples).
