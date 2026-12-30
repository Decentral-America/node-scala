# Decision: how the committedGeneratorsHash check is enforced (ECO-2109, ECO-2461)

Date: 2026-12-02, mechanism added 2026-12-29. Status: implemented, not activated on any network.

## Mechanism
`BlockDiffer.checkCommittedGeneratorsHash`
(`node/src/main/scala/com/decentralchain/state/diffs/BlockDiffer.scala`), run for every key block, including
snapshot sync and import:
- a header with a hash must carry the hash of the next period's committed generators at the last height of a
  generation period, and must not carry one at any other height;
- a header without a hash is accepted, **except** at the last height of a generation period at or above
  `enforce-committed-generators-hash-from-height`.

The setting is `dcc.blockchain.custom.functionality.enforce-committed-generators-hash-from-height`
(`FunctionalitySettings.enforceCommittedGeneratorsHashFromHeight`). Default `2147483647` = off; `0` = from genesis.
Period boundaries follow the DeterministicFinality activation height (`GenerationPeriod`), so nothing is required
before that feature is active. Blocks below the configured height validate as before, so history stays valid.

Producers: the miner sets the hash on key blocks, microblocks keep it, and a challenging block repeats the
challenged block's hash (`ChallengedHeader` has no field for it, so the original header signature only verifies
with the same value).

## Activation
| Network  | Value today                        | Who changes it |
|----------|------------------------------------|----------------|
| testnet  | off, pinned in `KnownChainParameters` | a release that changes the pin |
| stagenet | off, pinned in `KnownChainParameters` | a release that changes the pin |
| mainnet  | off (default), not pinned          | the mainnet node config, once the height is chosen |

Order: testnet, stagenet, mainnet. Before activating on a network, every block producer there must run a release
with this change: the challenging blocks of an older node omit the hash at boundaries and would be rejected. Every
validator of a network must use the same height, or the network can fork.
