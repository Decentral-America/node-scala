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

## Sizing (measured on testnet)
Rehearsal on 2026-12-10, run 48661694648, GitHub `ubuntu-latest` runner, peer sync from the public testnet node:

| measure | testnet result |
|---|---|
| height reached | 223,677 |
| replay time | 497 s (about 450 blocks/s) |
| data directory | 382 MB (about 1.7 KB per block) |

Linear extrapolation to mainnet (height 2,599,819 on 2026-12-02): about 1.6 hours and 4.5 GB. Treat both as floors: mainnet
blocks carry more transactions than testnet's. Budget **3 hours** and **100 GB** of disk until a mainnet run gives real
numbers. The job prints a `Sizing:` line on every successful run.

## Acceptance decision (ECO-2144, 2026-12-18)
- **Generalised job, block source, isolation:** done (`network` input; peer sync; isolation above).
- **Rehearsed against a scratch chain:** treated as met by the testnet rehearsal (run 48661694648). Testnet is not a
  throwaway chain, but the replay node is the same one the mainnet run uses: miner off, scratch wallet, one peer,
  no keys that matter, so the rehearsal touches nothing real and exercises the same job path end to end. A chain with
  its own genesis would add no information on peer sync or sizing. This is an interpretation, recorded here so the
  owner can overrule it.
- **Sizing from a test run:** met as a floor (testnet extrapolation); the 3 h / 100 GB budget stands until a mainnet run.
- **Not part of the acceptance criteria:** a successful mainnet replay. It is tracked under "Not done yet".

## Operator checklist to unblock the mainnet run (owner or node operator)
1. Find why the mainnet node closes inbound connections from the runner (allow-list, connection limit, or a
   handshake/version mismatch with 1.3.5). Allow the replay host, or give a stable peer address.
2. Dispatch `genesis-replay-check.yml` with `network = mainnet` and the peer; keep the `Sizing:` line from the log.
3. If no peer accepts it, use the exporter/`Importer` fallback above from a trusted node.
4. Replace the 3 h / 100 GB budget with the measured values.

## Not done yet
- **No mainnet replay has succeeded.** The 2026-12-02 run (46936273135) stayed at height 1: the peer kept closing the
  connection. The operators of the mainnet nodes must allow the replay host, or the exporter/`Importer` fallback must be
  used.
- The live mainnet still runs v1.3.5, so the replay checks the candidate against the legacy chain's history; a
  failure there is exactly the signal wanted but needs triage by a consensus owner.
