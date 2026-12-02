# Mainnet replay procedure (ECO-2144)

Goal: prove that a candidate node release re-applies the whole mainnet history and reaches the same state hashes,
without touching real mainnet. Decision context: `MAINNET-BAR-PLAN.md` D-1 (replay is separate from stagenet).

## Procedure
1. Dispatch **Genesis replay regression check** (`genesis-replay-check.yml`) with `network = mainnet` on the
   candidate commit. `testnet` remains the weekly default; `stagenet` is refused until it has public peers (ECO-2108).
2. The job builds the node, resolves the replay target (live tip minus 200, floor = network floor), writes a scratch
   config from the network's own config, starts the node with the **miner disabled**, a throwaway wallet, its own
   declared address and exactly one listed sync peer, and waits until the height target is reached.
3. It fails on `InvalidStateHash` before the target, on timeout, and reports legacy-BLS-DST acceptances.

## Decisions
- **Block source: peer sync**, not a snapshot. A snapshot is trusted state; a sync re-applies every block under the
  candidate code, which is the point. Fallback if no peer accepts the replay node: export blocks from a trusted node
  with the node's exporter and feed them to `Importer` (`node import`), which applies the same validation.
- **Isolation:** miner disabled, scratch seed and password, `declared-address` on loopback, a single peer, no
  funds, nothing signed. The replay node never mines and holds no key that matters. It is a read-only follower.
- **Network identity:** it uses mainnet's real chain id and genesis (that is what is being replayed); it is isolated by
  holding no keys and never producing, not by a different network name.

## Sizing (estimate, replace after a rehearsal)
- Testnet replay, GitHub runner (4 vCPU, 16 GB): ~195,000 blocks in 5 minutes (run 46452861749, 2026-11-30).
- Mainnet tip on 2026-12-02: height 2,599,819 (`/blocks/height`), node `DCC v1.3.5`. Linear extrapolation ~65 minutes if
  blocks are comparable; older mainnet blocks may carry more transactions, so budget **3 hours** and set the job
  `timeout-minutes` accordingly.
- Disk: not measured. Plan 100 GB for the RocksDB state plus logs until a real run gives the number.

## Not done yet
- **Rehearsal against a scratch chain and a measured sizing run** were not performed. From the machine that prepared
  this change the five mainnet seed peers in `decentralchain-mainnet.conf` and `mainnet-node.decentralchain.io:6868`
  did not accept P2P connections (REST on 443 works), so a peer sync from outside is unverified. The operators of those
  nodes must allow the replay host, or the exporter/`Importer` fallback must be used.
- The live mainnet still runs v1.3.5, so the replay checks the candidate against the legacy chain's history; a
  failure there is exactly the signal wanted but needs triage by a consensus owner.
