# renovate: image=eclipse-temurin tag=25-jre-noble
ARG baseImage=eclipse-temurin:25-jre-noble@sha256:e1f573688f5faf6da5726c0edc3a52bfd8b160f512532ba3aa5a37a79d5c9ffb
FROM $baseImage

ARG TARGETARCH
ARG CORRETTO_VERSION=2.6.0
# Must equal project/Dependencies.scala `rocksdbjni` (the version unit tests run against). The
# linux64 classifier jar carries linux64, aarch64, ppc64le, s390x and riscv64 natives.
# renovate: datasource=maven depName=org.rocksdb:rocksdbjni
ARG ROCKSDB_VERSION=11.14.0
# Supply-chain pinning: SHA-256 hashes verified from Maven Central at release time.
# Update alongside CORRETTO_VERSION.
ARG CORRETTO_AMD64_SHA256=78ac30290cd88e3db2d634a11664cf881c8155ea44ae989f2c399e0497a19fc7
ARG CORRETTO_ARM64_SHA256=e874e64c657c1ea3a1e5d15ffe20d7960010959e0867a659759ec8a4369551ef
# Maven Central publishes only SHA-1 for rocksdbjni; update alongside ROCKSDB_VERSION.
ARG ROCKSDB_LINUX64_SHA1=a2fc9c32df6000aaae9f8266a5bd5eb161d6f4c2

ENV DCC_LOG_LEVEL=INFO
ENV DCC_HEAP_SIZE=2g
ENV DCC_NETWORK=mainnet

SHELL ["/bin/bash", "-c"]

# Install wget for downloading runtime JARs. The other packages are named so that the digest-pinned base's
# copies are upgraded to the Ubuntu security fixes: libc6, libc-bin and locales (CVE-2026-136270,
# 2.39-0ubuntu8.14), login and passwd (CVE-2026-150246, 1:4.13+dfsg1-4ubuntu3.4), dpkg and perl-base (Ubuntu security updates).
# Drop each once the pinned base image already carries the fixed version.
RUN apt-get update && apt-get install -y --no-install-recommends wget libc6 libc-bin locales login passwd dpkg perl-base && rm -rf /var/lib/apt/lists/*

# Node files
ENV WVDATA=/var/lib/dcc
ENV WVLOG=/var/log/dcc
ENV DCC_INSTALL_PATH=/usr/share/dcc
ENV DCC_CONFIG=/etc/dcc/dcc.conf

RUN set -euo pipefail && \
    if [ "$TARGETARCH" = "amd64" ]; then \
        export CORRETTO_ARCH="linux-x86_64"; \
        export CORRETTO_SHA256="${CORRETTO_AMD64_SHA256}"; \
    elif [ "$TARGETARCH" = "arm64" ]; then \
        export CORRETTO_ARCH="linux-aarch_64"; \
        export CORRETTO_SHA256="${CORRETTO_ARM64_SHA256}"; \
    else \
        echo "ERROR: Unsupported TARGETARCH=${TARGETARCH}" >&2; exit 1; \
    fi && \
    export CORRETTO_JAR="AmazonCorrettoCryptoProvider-${CORRETTO_VERSION}-${CORRETTO_ARCH}.jar" && \
    export ROCKSDB_JAR="rocksdbjni-${ROCKSDB_VERSION}-linux64.jar" && \
    mkdir -p "${DCC_INSTALL_PATH}/lib" && \
    wget -q "https://repo1.maven.org/maven2/software/amazon/cryptools/AmazonCorrettoCryptoProvider/${CORRETTO_VERSION}/${CORRETTO_JAR}" \
         -O "${DCC_INSTALL_PATH}/lib/software.amazon.cryptools.${CORRETTO_JAR}" && \
    echo "${CORRETTO_SHA256}  ${DCC_INSTALL_PATH}/lib/software.amazon.cryptools.${CORRETTO_JAR}" | sha256sum -c - && \
    wget -q "https://repo1.maven.org/maven2/org/rocksdb/rocksdbjni/${ROCKSDB_VERSION}/${ROCKSDB_JAR}" \
         -O "${DCC_INSTALL_PATH}/lib/org.rocksdb.${ROCKSDB_JAR}" && \
    echo "${ROCKSDB_LINUX64_SHA1}  ${DCC_INSTALL_PATH}/lib/org.rocksdb.${ROCKSDB_JAR}" | sha1sum -c -

# Setup node
COPY entrypoint.sh $DCC_INSTALL_PATH/bin/entrypoint.sh
RUN mkdir -p $WVDATA $WVLOG; \
    # Create user
    groupadd -r dcc --gid=999; \
    useradd --no-log-init -r -g dcc --uid=999 --home-dir=$WVDATA --shell=/bin/bash dcc

RUN --mount=type=bind,source=target,target=/tmp/ \
    # Unpack tgz packages
    tar zxf /tmp/dcc.tgz -C $DCC_INSTALL_PATH --strip-components=1 --exclude '*AmazonCorrettoCryptoProvider*.jar' --exclude '*conscrypt*.jar' --exclude '*rocksdbjni*' && \
    tar zxf /tmp/dcc-grpc-server.tgz -C $DCC_INSTALL_PATH --strip-components=1 && \
    # Set permissions
    chown -R dcc:dcc $WVDATA $WVLOG $DCC_INSTALL_PATH && chmod 755 $WVDATA $WVLOG;

# Only expose REST API and mainnet P2P by default; override in docker-compose for other networks
EXPOSE 6869 6868
VOLUME $WVDATA
VOLUME $WVLOG
VOLUME $DCC_INSTALL_PATH/lib/plugins
WORKDIR $WVDATA

HEALTHCHECK CMD wget -q -O /dev/null http://localhost:6869/node/status || exit 1

STOPSIGNAL SIGINT
USER dcc
ENTRYPOINT ["/usr/share/dcc/bin/entrypoint.sh"]
