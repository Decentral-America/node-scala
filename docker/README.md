# DecentralChain Node in Docker

Run a full DecentralChain blockchain node using Docker. The image supports all three networks — mainnet, testnet, and stagenet — and can be configured via environment variables or a mounted configuration file.

## Quick start

From a checkout of this repository:

```sh
docker run -d \
  --name dcc-node \
  -p 6869:6869 \
  -p 6868:6868 \
  -v "$PWD/node/decentralchain-testnet.conf:/etc/dcc/dcc.conf:ro" \
  -e DCC_NETWORK=TESTNET \
  -e DCC_WALLET_PASSWORD=change-me \
  -e DCC_REST_API_BIND=0.0.0.0 \
  ghcr.io/decentral-america/node-scala:testnet-latest
```

> A network config is required at `/etc/dcc/dcc.conf` (`node/decentralchain-mainnet.conf`, `-testnet.conf` or `-stagenet.conf`); without one the container exits with code 64. `DCC_NETWORK` alone selects a built-in chain definition that is not the DecentralChain network. A wallet password is also required. `DCC_REST_API_BIND=0.0.0.0` is needed for the published REST port to be reachable from the host.
>
> **Port 6869** — REST API (HTTP)  
> **Port 6868** — P2P node communication

---

## Image tags

| Tag | Description |
|-----|-------------|
| `mainnet-latest` | Latest build targeting DecentralChain mainnet |
| `testnet-latest` | Latest build targeting DecentralChain testnet |
| `stagenet-latest` | Latest build targeting DecentralChain stagenet |
| `sha-<commit>` | Pinned build by git commit SHA |

---

## Configuration

### Via environment variables

| Variable | Default | Description |
|----------|---------|-------------|
| `DCC_NETWORK` | `MAINNET` | Target network: `MAINNET`, `TESTNET`, or `STAGENET` |
| `DCC_HEAP_SIZE` | `2g` | JVM heap size passed to `-Xmx` |
| `DCC_LOG_LEVEL` | `DEBUG` | Log verbosity: `OFF`, `ERROR`, `WARN`, `INFO`, `DEBUG`, `TRACE` |
| `DCC_REST_API_BIND` | `127.0.0.1` | Address the REST API binds to; use `0.0.0.0` to publish the port |
| `DCC_WALLET_SEED` | — | Base58-encoded wallet seed (written to `wallet.dat` at startup) |
| `DCC_WALLET_PASSWORD` | — | Password for the wallet file |
| `JAVA_OPTS` | — | Additional JVM options (e.g. `-Dlogback.configurationFile=...`) |

### Via mounted config file

Override any setting by editing a copy of the network config and mounting it:

```sh
docker run -d \
  --name dcc-node \
  -p 6869:6869 \
  -p 6868:6868 \
  -v "$PWD/node/decentralchain-mainnet.conf:/etc/dcc/dcc.conf:ro" \
  -e DCC_NETWORK=MAINNET \
  ghcr.io/decentral-america/node-scala:mainnet-latest
```

The entrypoint merges the mounted file with the built-in network defaults using HOCON include resolution.

---

## Persisting data

Mount a volume to keep blockchain state across container restarts:

```sh
docker run -d \
  --name dcc-node \
  -p 6869:6869 \
  -p 6868:6868 \
  -v dcc-data:/var/lib/dcc \
  -v "$PWD/node/decentralchain-mainnet.conf:/etc/dcc/dcc.conf:ro" \
  -e DCC_NETWORK=MAINNET \
  -e DCC_WALLET_PASSWORD \
  ghcr.io/decentral-america/node-scala:mainnet-latest
```

The node stores its data at `/var/lib/dcc` inside the container.

---

## Docker Compose example

```yaml
services:
  dcc-node:
    image: ghcr.io/decentral-america/node-scala:mainnet-latest
    container_name: dcc-node
    restart: unless-stopped
    ports:
      - "6869:6869"
      - "6868:6868"
    environment:
      DCC_NETWORK: MAINNET
      DCC_HEAP_SIZE: 4g
      DCC_LOG_LEVEL: INFO
      DCC_WALLET_SEED: "${DCC_WALLET_SEED}"
      DCC_WALLET_PASSWORD: "${DCC_WALLET_PASSWORD}"
    volumes:
      - dcc-data:/var/lib/dcc
      - ./node/decentralchain-mainnet.conf:/etc/dcc/dcc.conf:ro
    healthcheck:
      test: ["CMD", "curl", "-f", "http://localhost:6869/node/status"]
      interval: 30s
      timeout: 10s
      retries: 5
      start_period: 60s

volumes:
  dcc-data:
```

Store secrets in a `.env` file (never commit to version control):

```
DCC_WALLET_SEED=your_base58_wallet_seed_here
DCC_WALLET_PASSWORD=your_wallet_password_here
```

---

## REST API

Once running, the REST API is available at `http://localhost:6869`. Key endpoints:

| Endpoint | Description |
|----------|-------------|
| `GET /node/status` | Node synchronisation status |
| `GET /node/version` | Node version string |
| `GET /blocks/height` | Current blockchain height |
| `GET /addresses` | List node wallet addresses |

Full API reference: see the `swagger.json` bundled in the image or the online documentation in the [docs](../docs) directory.

---

## Building from source

```sh
# Build the distribution tarball first
sbt --batch buildTarballsForDocker

# Build the Docker image
docker build -t decentralchain/node-scala:local ./docker
```

---

## Security notes

- The container runs as a non-root user (`dcc`, UID 999) by default.
- Wallet seeds are written to a temporary file with `chmod 600` and cleaned up on exit.
- The `DCC_WALLET_SEED` environment variable is not logged.
- The REST API is bound to `0.0.0.0` by default. In production, place it behind a reverse proxy and restrict public exposure.

For the project security policy, see [SECURITY.md](../SECURITY.md).
