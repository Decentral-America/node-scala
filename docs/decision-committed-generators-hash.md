# Decision: how the committedGeneratorsHash check is enforced (ECO-2109)

Date: 2026-12-02. Status: recorded for the stagenet genesis; enforcement gap is known and deferred.

## What exists
`MAINNET-LAUNCH.md` names a setting `enforce-committed-generators-hash-from-height`. **No such setting exists in
node-scala.** The real mechanism is `BlockDiffer.checkCommittedGeneratorsHash`
(`node/src/main/scala/com/decentralchain/state/diffs/BlockDiffer.scala`):
- header without a hash (`None`): accepted at every height, always;
- header with a hash (`Some(h)`): must equal the hash of the next period's committed generators at the last height
  of a generation period, and must be absent at every other height.

## Consequence
Because `None` is always accepted, a producer can omit the hash at a period boundary and other nodes still accept the
block. The check validates a hash that is present; it does not require one. It is not an enforced guarantee today.

## Decision
- Do not add a config setting and do not change consensus code in this ticket. Making the hash mandatory at period
  boundaries is a consensus change that needs an activation height, an all-producers-upgraded rollout and its own
  audit.
- Stagenet is created fresh with current code on every validator (genesis pins in `KnownChainParameters`), so every
  honest producer already emits the hash; the gap only matters against a malicious or outdated producer.
- Track the mandatory-at-boundary change as a follow-up before mainnet promotion, and correct `MAINNET-LAUNCH.md` to
  refer to this mechanism instead of the non-existent setting.
