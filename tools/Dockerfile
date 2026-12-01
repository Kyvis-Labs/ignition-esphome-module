# Shared tooling image for this repository: build, test, lint and module signing.
#
# Used by the devcontainer, scripts/tools.ps1 / scripts/tools.sh and the release workflow, so every
# place runs the same JDK, Maven and module signer. The image never contains signing keys; the key
# folder is bind-mounted read-only only for a signing run (see docs/module-signing.md).
#
# Build: docker build -t lokomoti/esphome-tools:local tools

# maven:3.9-eclipse-temurin-17 (Maven 3.9.16, Temurin 17.0.20.1, Ubuntu 24.04), pinned by digest.
ARG BASE_IMAGE=maven:3.9-eclipse-temurin-17@sha256:1a352420f7aba21f5ad08df31bab55f74c013fb491f1ae8ab1dd7ff9ed698584

# rhysd/actionlint 1.7.12, pinned by digest.
FROM rhysd/actionlint:1.7.12@sha256:b1934ee5f1c509618f2508e6eb47ee0d3520686341fec936f3b79331f9315667 AS actionlint

# ---------------------------------------------------------------------------------------------
# Base: optionally trust extra CA certificates (e.g. a TLS-inspecting proxy root) placed in
# tools/certs/*.crt. That folder is gitignored; with no certificates this stage changes nothing.
# ---------------------------------------------------------------------------------------------
FROM ${BASE_IMAGE} AS base
COPY certs/ /tmp/extra-ca/
RUN set -e; \
    for f in /tmp/extra-ca/*.crt; do \
        [ -e "$f" ] || continue; \
        n="$(basename "$f" .crt)"; \
        cp "$f" "/usr/local/share/ca-certificates/extra-$n.crt"; \
        keytool -importcert -noprompt -cacerts -storepass changeit -alias "extra-$n" -file "$f" >/dev/null; \
        echo "Trusting extra CA: $n"; \
    done; \
    update-ca-certificates >/dev/null; \
    rm -rf /tmp/extra-ca

# ---------------------------------------------------------------------------------------------
# Inductive Automation module-signer, built from a reviewed, pinned commit.
# ce362b1 (2026-04-28) adds .p12 keystore support. Reviewed: signs every non-directory zip entry
# with SHA256withRSA, stores them in signatures.properties keyed by "/<entry name>", and adds the
# PKCS#7 chain as certificates.p7b.
# ---------------------------------------------------------------------------------------------
FROM base AS signer-build
ARG SIGNER_REPO=https://github.com/inductiveautomation/module-signer.git
ARG SIGNER_COMMIT=ce362b134d03ea35e97df88528d2ccb3d2258da1
WORKDIR /src
RUN git init -q . \
 && git fetch -q --depth 1 "$SIGNER_REPO" "$SIGNER_COMMIT" \
 && git checkout -q FETCH_HEAD \
 && test "$(git rev-parse HEAD)" = "$SIGNER_COMMIT" \
 && mvn -B -ntp -q package \
 && cp target/module-signer-1.0.0-SNAPSHOT-jar-with-dependencies.jar /module-signer.jar

# ---------------------------------------------------------------------------------------------
# Tools image.
# ---------------------------------------------------------------------------------------------
FROM base AS tools

# Fetch packages over HTTPS: avoids stale HTTP caches in proxies/CDNs between us and the mirror.
RUN sed -i 's#http://#https://#g' /etc/apt/sources.list.d/ubuntu.sources \
 && apt-get update \
 && apt-get install -y --no-install-recommends zip unzip shellcheck openssh-client less procps \
 && rm -rf /var/lib/apt/lists/*

COPY --from=actionlint /usr/local/bin/actionlint /usr/local/bin/actionlint
COPY --from=signer-build /module-signer.jar /opt/module-signer/module-signer.jar

COPY src/VerifyModuleSignature.java /opt/tools/src/
RUN javac -d /opt/tools/classes /opt/tools/src/VerifyModuleSignature.java

COPY bin/ /opt/tools/bin/
RUN chmod 755 /opt/tools/bin/*.sh

ENV PATH="/opt/tools/bin:${PATH}" \
    MODULE_SIGNER_JAR=/opt/module-signer/module-signer.jar

WORKDIR /work
