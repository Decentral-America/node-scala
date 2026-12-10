# node-it consensus evidence, 2026-12-02 (ECO-2111)

Run: https://github.com/Decentral-America/node-scala/actions/runs/46934942435 (`node-it.yml`, workflow_dispatch,
suite `com.decentralchain.it.sync.finalization.*`, one suite at a time as the workflow sets).
Commit under test: `51fe5cd0e950876649143091a0aa43fa9ab3c1d5` (branch `eco-2109`: main `c421826af4` plus the stagenet
genesis and chain pins; no consensus code changed). Result: **success, 5 suites, 7 tests, 0 failed, 0 flaky.**

| Suite | Test | Time |
|---|---|---|
| TwoNodesFinalizationTestSuite | finalization activated and works | 42.9 s |
| DegradedLinkHotStuffTestSuite | keeps finalizing without any node's finalizedHeight regressing | 15.0 s |
| FourNodeHotStuffTestSuite | finalizes on every node without halting or forking | 42.6 s |
| FourNodeHotStuffTestSuite | keeps safety when a generator crashes, and the node re-syncs on restart | 35.5 s |
| FourNodeHotStuffTestSuite | keeps safety across a network partition (no divergent finality) | 40.4 s |
| FourNodeHotStuffAuthoritativeTestSuite | starts up, finalizes on every node, and never regresses with the authoritative hook firing on every commit | 20.5 s |
| OneNodeFinalizationTestSuite | finalization activated and works | 1 min 48 s |

## Scope and limits
- This ran on GitHub's Linux runner, not locally on a developer machine.
- The candidate is not the final release: ECO-2112 cuts the release, and the same dispatch must be re-run on the
  tagged commit (`node-it.yml` also runs automatically on `v*` tags) and its result appended here.
- Windows and macOS build coverage: `.github/workflows/portability.yml` (this change).

## v1.8.4 (2026-12-10)

- Tag run: https://github.com/Decentral-America/node-scala/actions/runs/48606222645 on `v1.8.4` (`8210df6b`):
  **failure, 5 suites aborted on startup.** Test-harness fault: since ECO-403 the image entrypoint exits 64 when it
  has neither `/etc/dcc/dcc.conf` nor an argument, and `node-it` provided neither.
- Re-run with the harness fix (`eco-2112-nodeit`: `8210df6b` plus one line in `node-it/.../Docker.scala`, no
  production code changed): https://github.com/Decentral-America/node-scala/actions/runs/48619846075,
  **success, 5 suites, 7 tests, 0 failed.**
- Release image: `ghcr.io/decentral-america/node-scala@sha256:e18c597b7cfd60dd3444169b47a6d94846d1c51b100c96c9cb33f4a6aea8e612`
  (tag `1.8.4`).
