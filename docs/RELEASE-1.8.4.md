# Release v1.8.4: cut and testnet rollout checklist (ECO-2112)

Contents (all merged to `main` first): DEB postinst fix (ECO-402), Docker entrypoint and README (ECO-403), Windows-safe
checkout (ECO-404), wildcard launcher classpath (ECO-405), audit-readiness re-baseline (ECO-2110), stagenet genesis and
chain pins (ECO-2109).

## Cut (needs merged PRs and a maintainer review: `main` requires one approval)
1. Merge, in this order: #107 (base-image CVE fix; `main`'s image scan fails without it), #102 (405), #101 (402),
   #98 (403), #100 (2110), #103 (2109), this PR. #99 (404) is already merged.
2. `git tag v1.8.4 <merge sha>` and push the tag. The tag push does **not** build the image: `publish-node-scala.yml`
   only runs on `workflow_dispatch` or when called by `ci.yml` on `main`. Either:
   - dispatch it on the tag: `gh workflow run publish-node-scala.yml --ref v1.8.4 -f docker-tags=1.8.4`
     (builds, scans, attests and pushes an image versioned 1.8.4); or
   - publish a GitHub release on the merge commit: `on-release-published.yml` re-tags the image `main` already built
     (that build predates the tag, so it reports a `1.8.4-dev-<sha>` version) and also publishes the JARs and the
     RIDE Runner image.

   `node-it.yml` runs on the tag push: append its result to `docs/node-it-evidence-2026-12-02.md`.
3. Record the image digest from the publish or release run.

## Roll (needs testnet access: kubectl context for the three LKE pods, SSH to the VPS main node)
Follow `infra/runbooks/staggered-node-rollout.md`: one node at a time, main first, health check
(`/node/status`, height advancing, same block id) between nodes. Pin the digest in `vps-image.env` and `nodes.yaml`.

## Verify
- `scripts/check-digest-parity.sh`: tag, image digest and the digest on all four nodes identical.
- One block id at the same height on all four nodes.
- Pin the digest so ghcr cleanup keeps it.
