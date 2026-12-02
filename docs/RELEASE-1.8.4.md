# Release v1.8.4: cut and testnet rollout checklist (ECO-2112)

Contents (all merged to `main` first): DEB postinst fix (ECO-402), Docker entrypoint and README (ECO-403), Windows-safe
checkout (ECO-404), wildcard launcher classpath (ECO-405), audit-readiness re-baseline (ECO-2110), stagenet genesis and
chain pins (ECO-2109).

## Cut (needs merged PRs and a maintainer review: `main` requires one approval)
1. Merge, in this order: #99 (404), #102 (405), #101 (402), #98 (403), #100 (2110), #103 (2109), this PR.
2. `git tag v1.8.4 <merge sha>` and push the tag; `publish-node-scala.yml` builds, attests and pushes the image.
   `node-it.yml` also runs on the tag: append its result to `docs/node-it-evidence-2026-12-02.md`.
3. Record the image digest from the publish run.

## Roll (needs testnet access: kubectl context for the three LKE pods, SSH to the VPS main node)
Follow `infra/runbooks/staggered-node-rollout.md`: one node at a time, main first, health check
(`/node/status`, height advancing, same block id) between nodes. Pin the digest in `vps-image.env` and `nodes.yaml`.

## Verify
- `scripts/check-digest-parity.sh`: tag, image digest and the digest on all four nodes identical.
- One block id at the same height on all four nodes.
- Pin the digest so ghcr cleanup keeps it.
