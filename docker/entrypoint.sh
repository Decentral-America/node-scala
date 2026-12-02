#!/bin/bash
set -euo pipefail

JAVA_OPTS="-XX:+ExitOnOutOfMemoryError
  -Xmx${DCC_HEAP_SIZE}
  --add-opens=java.base/java.util.concurrent.atomic=ALL-UNNAMED
  --add-opens=java.base/sun.nio.ch=ALL-UNNAMED
  -Dlogback.stdout.level=${DCC_LOG_LEVEL}
  -Dlogback.root.level=${DCC_LOG_LEVEL}
  -Dlogback.file.directory=${WVLOG}
  -Dlogback.file.level=TRACE
  -Ddcc.config.directory=/etc/dcc
  -Ddcc.defaults.blockchain.type=${DCC_NETWORK}
  -Ddcc.directory=${WVDATA}
  -Ddcc.rest-api.bind-address=${DCC_REST_API_BIND:-127.0.0.1}
  ${JAVA_OPTS:-}"

# Log non-sensitive JVM options only
echo "Node starting with DCC_NETWORK=${DCC_NETWORK}, DCC_HEAP_SIZE=${DCC_HEAP_SIZE}" | tee -a ${WVLOG}/dcc.log

# Write wallet secrets to a temp config file (not visible in ps/cmdline)
DCC_SECRETS_CONF=$(mktemp /tmp/dcc-secrets.XXXXXX.conf)
chmod 600 "$DCC_SECRETS_CONF"
trap 'rm -f "$DCC_SECRETS_CONF" /tmp/dcc-combined.*.conf' EXIT

HAS_SECRETS=false
if [ -n "${DCC_WALLET_SEED:-}" ] ; then
  printf 'dcc.wallet.seed="%s"\n' "$DCC_WALLET_SEED" >> "$DCC_SECRETS_CONF"
  unset DCC_WALLET_SEED
  HAS_SECRETS=true
fi

if [ -n "${DCC_WALLET_PASSWORD:-}" ] ; then
  printf 'dcc.wallet.password="%s"\n' "$DCC_WALLET_PASSWORD" >> "$DCC_SECRETS_CONF"
  unset DCC_WALLET_PASSWORD
  HAS_SECRETS=true
fi

EXEC_ARGS=()
if [ $# -eq 0 ] && [ -f /etc/dcc/dcc.conf ] ; then
  if [ "$HAS_SECRETS" = true ] ; then
    # Create a wrapper config that includes secrets (higher priority) and user config
    COMBINED_CONF=$(mktemp /tmp/dcc-combined.XXXXXX.conf)
    chmod 600 "$COMBINED_CONF"
    printf 'include file("/etc/dcc/dcc.conf")\ninclude file("%s")\n' "$DCC_SECRETS_CONF" > "$COMBINED_CONF"
    EXEC_ARGS=("$COMBINED_CONF")
  else
    EXEC_ARGS=("/etc/dcc/dcc.conf")
  fi
elif [ $# -eq 0 ] ; then
  if [ "$HAS_SECRETS" = true ] ; then
    # No config mounted: run on the network defaults, with only the wallet secrets from the environment
    EXEC_ARGS=("$DCC_SECRETS_CONF")
  else
    echo "ERROR: no node configuration. Mount a config at /etc/dcc/dcc.conf or set DCC_WALLET_PASSWORD (and optionally DCC_WALLET_SEED)." >&2
    exit 64
  fi
else
  EXEC_ARGS=("$@")
fi

exec java $JAVA_OPTS -cp "$DCC_INSTALL_PATH/lib/plugins/*:$DCC_INSTALL_PATH/lib/*" com.decentralchain.Application "${EXEC_ARGS[@]}"
