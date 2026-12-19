# syntax=docker/dockerfile:1
# Off-VM encrypted backup and restore CLI tool image (GOP-18, CIT-14, ADR-0022, ADR-0026).
# Supplies bash, PostgreSQL 17 client (pg_dump, pg_restore, psql), MongoDB tools (mongodump, mongorestore),
# age, AWS CLI v2 (OCI Object Storage S3 compatibility API), curl, jq, GNU coreutils (sha256sum, date -d), gzip and tar.
FROM mirror.gcr.io/library/golang:1-trixie AS mongo-tools
ARG MONGO_TOOLS_VERSION=100.20.1
WORKDIR /src
# hadolint ignore=DL3062
RUN git clone --depth 1 --branch "${MONGO_TOOLS_VERSION}" https://github.com/mongodb/mongo-tools.git . \
    && rm -rf vendor \
    && go get golang.org/x/net@latest golang.org/x/crypto@latest \
    && go mod tidy \
    && mkdir -p /out \
    && CGO_ENABLED=0 go build -mod=readonly -ldflags="-s -w" -o /out/mongodump ./mongodump/main/mongodump.go \
    && CGO_ENABLED=0 go build -mod=readonly -ldflags="-s -w" -o /out/mongorestore ./mongorestore/main/mongorestore.go

FROM mirror.gcr.io/library/debian:trixie-slim@sha256:353279db7fe205451ab3aaf24621c31ce51c344b72fc8a1e9e8003dc03833747
# hadolint ignore=DL3005,DL3008
RUN apt-get update \
    && apt-get upgrade -y --no-install-recommends \
    && apt-get install -y --no-install-recommends \
        age \
        awscli \
        bash \
        ca-certificates \
        coreutils \
        curl \
        gawk \
        grep \
        gzip \
        jq \
        libgssapi-krb5-2 \
        postgresql-client-17 \
        sed \
        tar \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 app \
    && useradd --uid 10001 --gid 10001 --create-home app
COPY --from=mongo-tools /out/mongodump /out/mongorestore /usr/local/bin/
ENV HOME=/tmp
USER 10001
WORKDIR /home/app
ENTRYPOINT ["bash"]
