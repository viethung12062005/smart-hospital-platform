# syntax=docker/dockerfile:1
# Immutable audit copy and hash-chain verification CLI tool image (GOP-19, CIT-14, ADR-0023, ADR-0026).
# Supplies bash, Python 3, Azure CLI (in-cluster Azurite source), AWS CLI v2 (OCI Object Storage S3 target),
# curl, jq, GNU coreutils (sha256sum), gzip and tar.
FROM mirror.gcr.io/library/debian:trixie-slim@sha256:353279db7fe205451ab3aaf24621c31ce51c344b72fc8a1e9e8003dc03833747
# hadolint ignore=DL3005,DL3008
RUN apt-get update \
    && apt-get upgrade -y --no-install-recommends \
    && apt-get install -y --no-install-recommends \
        awscli \
        azure-cli \
        bash \
        ca-certificates \
        coreutils \
        curl \
        gzip \
        jq \
        python3 \
        tar \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 app \
    && useradd --uid 10001 --gid 10001 --create-home app
ENV HOME=/tmp \
    AZURE_CONFIG_DIR=/tmp/.azure
USER 10001
WORKDIR /home/app
ENTRYPOINT ["bash"]
