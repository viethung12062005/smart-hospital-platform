# syntax=docker/dockerfile:1
# Keycloak with the SHP login theme and extensions (IAM-03, ADR-0017). Build context = repo root:
#   docker build -f identity/keycloak/Dockerfile .
# The base is the Keycloak version every environment runs (docs/04-devops/keycloak.md), pinned by the digest of its latest
# rebuild (26.8.3-0). The provider JAR is only copied: `start` (cluster) and `start-dev` (local) run the
# Quarkus build themselves, as they do with the stock image.
FROM mirror.gcr.io/library/maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY . .
RUN --mount=type=cache,target=/root/.m2 mvn -B -q -pl identity/keycloak -am package -DskipTests -Dspotless.check.skip=true -Djacoco.skip=true

FROM quay.io/keycloak/keycloak:26.8.3@sha256:d4b6ba7b426d96b94d4b47d631d6eaa435c86a4857785491522aec92c51bc222 AS kc-base

# OS package fixes for the ubi9-micro base (no package manager inside it): a UBI9 stage upgrades pinned glibc*, sqlite-libs, nspr and
# nss* versions in a copy of the base root file system, verifies the package diff and rpm -V integrity, then copies only the files of
# the changed packages (parent directories first, so they keep the modes of the base) and a rebuilt rollback-journal rpmdb.sqlite
# back onto the base. nspr and nss carry CVE-2026-149235 (HIGH in trivy).
# Drop this stage when the pinned base above already carries glibc >= 2.34-290.el9_9.3, sqlite-libs >= 3.34.1-13.el9_9,
# nspr >= 4.39.0-8.el9_8 and nss, nss-softokn, nss-softokn-freebl, nss-sysinit, nss-util >= 3.124.0-8.el9_8.
FROM registry.access.redhat.com/ubi9/ubi:9.9-1797914121@sha256:a4b526ded4838f37fb5a3dc14ff242e61444b765ca261caf7ce8a40061f476d5 AS os-patch
SHELL ["/bin/bash", "-euo", "pipefail", "-c"]
# Exact pins fail the build on purpose when Red Hat removes a version; raise the pins or drop this stage when that happens.
ARG GLIBC_VERSION=2.34-290.el9_9.3
ARG SQLITE_LIBS_VERSION=3.34.1-13.el9_9
ARG NSPR_VERSION=4.39.0-8.el9_8
ARG NSS_VERSION=3.124.0-8.el9_8
COPY --from=kc-base / /rootfs
# hadolint shell=/bin/bash
RUN rpm --root /rootfs --import /etc/pki/rpm-gpg/RPM-GPG-KEY-redhat-release \
 && rpm --root /rootfs -qa --qf '%{NEVRA}\n' | LC_ALL=C sort > /tmp/pkgs-before \
 && rpm --root /rootfs -qa --qf '%{NEVRA}\t%{NAME}\n' | LC_ALL=C sort > /tmp/pkgs-before.map \
 && dnf -y --installroot=/rootfs --releasever=9 --setopt=install_weak_deps=0 --setopt=tsflags=nodocs upgrade \
      "glibc-${GLIBC_VERSION}" \
      "glibc-common-${GLIBC_VERSION}" \
      "glibc-langpack-en-${GLIBC_VERSION}" \
      "sqlite-libs-${SQLITE_LIBS_VERSION}" \
      "nspr-${NSPR_VERSION}" \
      "nss-${NSS_VERSION}" \
      "nss-softokn-${NSS_VERSION}" \
      "nss-softokn-freebl-${NSS_VERSION}" \
      "nss-sysinit-${NSS_VERSION}" \
      "nss-util-${NSS_VERSION}" \
 && dnf -y --installroot=/rootfs clean all \
 && rpm --root /rootfs -qa --qf '%{NEVRA}\n' | LC_ALL=C sort > /tmp/pkgs-after \
 && comm -23 /tmp/pkgs-before /tmp/pkgs-after > /tmp/pkgs-removed \
 && comm -13 /tmp/pkgs-before /tmp/pkgs-after > /tmp/pkgs-added \
 && test -s /tmp/pkgs-added \
 && while IFS= read -r nevra; do \
      name=$(awk -F'\t' -v k="$nevra" '$1 == k { print $2 }' /tmp/pkgs-before.map) || exit 1; \
      case "$name" in glibc*|sqlite-libs|nspr|nss|nss-softokn|nss-softokn-freebl|nss-sysinit|nss-util) ;; *) echo "unexpected removed package: $nevra" >&2; exit 1 ;; esac; \
    done < /tmp/pkgs-removed \
 && while IFS= read -r nevra; do \
      name=$(rpm --root /rootfs -q --qf '%{NAME}' "$nevra") || exit 1; \
      evr=$(rpm --root /rootfs -q --qf '%{EVR}' "$nevra") || exit 1; \
      case "$name" in \
        glibc|glibc-common|glibc-langpack-en) test "$evr" = "$GLIBC_VERSION" || { echo "wrong version for $nevra: $evr" >&2; exit 1; } ;; \
        sqlite-libs) test "$evr" = "$SQLITE_LIBS_VERSION" || { echo "wrong version for $nevra: $evr" >&2; exit 1; } ;; \
        nspr) test "$evr" = "$NSPR_VERSION" || { echo "wrong version for $nevra: $evr" >&2; exit 1; } ;; \
        nss|nss-softokn|nss-softokn-freebl|nss-sysinit|nss-util) test "$evr" = "$NSS_VERSION" || { echo "wrong version for $nevra: $evr" >&2; exit 1; } ;; \
        *) echo "unexpected added package: $nevra" >&2; exit 1 ;; \
      esac; \
    done < /tmp/pkgs-added \
 && for spec in \
      "glibc:${GLIBC_VERSION}" \
      "glibc-common:${GLIBC_VERSION}" \
      "glibc-langpack-en:${GLIBC_VERSION}" \
      "sqlite-libs:${SQLITE_LIBS_VERSION}" \
      "nspr:${NSPR_VERSION}" \
      "nss:${NSS_VERSION}" \
      "nss-softokn:${NSS_VERSION}" \
      "nss-softokn-freebl:${NSS_VERSION}" \
      "nss-sysinit:${NSS_VERSION}" \
      "nss-util:${NSS_VERSION}"; do \
      pkg=${spec%%:*}; want=${spec#*:}; \
      got=$(rpm --root /rootfs -q --qf '%{EVR}' "$pkg") || exit 1; \
      if [[ "$got" != "$want" ]]; then echo "version mismatch for $pkg: got $got, want $want" >&2; exit 1; fi; \
    done \
 && mapfile -t changed < /tmp/pkgs-added \
 && rpm --root /rootfs -V "${changed[@]}" \
 && rpm --root /rootfs -q --qf '[%{FILENAMES}|%{FILESTATES:fstate}|%{FILEFLAGS:fflags}\n]' "${changed[@]}" > /tmp/owned \
 && : > /tmp/files-raw \
 && while IFS='|' read -r f state flags; do \
      if [[ -e "/rootfs$f" || -L "/rootfs$f" ]]; then \
        case "$f" in \
          /bin/*|/sbin/*|/lib/*|/lib64/*) top=${f#/}; top=${top%%/*}; if [[ -L "/rootfs/$top" ]]; then f="/usr$f"; fi ;; \
        esac; \
        printf '%s\n' "${f#/}" >> /tmp/files-raw || exit 1; \
      elif [[ "$state" == "not installed" || "$flags" == *g* || "$flags" == *d* ]]; then \
        continue; \
      else \
        echo "missing package file: $f (state=$state flags=$flags)" >&2; exit 1; \
      fi; \
    done < /tmp/owned \
 && LC_ALL=C sort -u /tmp/files-raw > /tmp/files \
 && test -s /tmp/files \
 && { cat /tmp/files; echo var/lib/rpm/rpmdb.sqlite; } | awk -F/ '{ p = ""; for (i = 1; i < NF; i++) { p = p (i > 1 ? "/" : "") $i; print p } }' | LC_ALL=C sort -u > /tmp/dirs \
 && cp -a /rootfs/var/lib/rpm /tmp/rpm \
 && rm -rf /rootfs/var/lib/rpm \
 && mv /tmp/rpm /rootfs/var/lib/rpm \
 && rpmdb --root /rootfs --rebuilddb \
 && python3 -c 'import sqlite3; c=sqlite3.connect("/rootfs/var/lib/rpm/rpmdb.sqlite"); m=c.execute("PRAGMA journal_mode=DELETE").fetchone()[0]; c.close(); assert m=="delete", m' \
 && mkdir /patch \
 && tar -C /rootfs --numeric-owner -cf - --no-recursion -T /tmp/dirs | tar -C /patch -xp --numeric-owner -f - \
 && tar -C /rootfs --numeric-owner -cf - --no-recursion -T /tmp/files | tar -C /patch -xp --numeric-owner -f - \
 && tar -C /rootfs --numeric-owner -cf - --no-recursion var/lib/rpm var/lib/rpm/rpmdb.sqlite | tar -C /patch -xp --numeric-owner -f - \
 && for d in bin sbin lib lib64; do \
      if [[ -e "/patch/$d" && ! -L "/patch/$d" ]]; then echo "UsrMerge link would be clobbered: /patch/$d" >&2; exit 1; fi; \
    done

FROM kc-base AS keycloak
COPY --from=os-patch /patch/ /
COPY --from=build /src/identity/keycloak/target/shp-keycloak.jar /opt/keycloak/providers/shp-keycloak.jar

# Cluster image (`--target optimized`, started with `start --optimized`): the Quarkus build runs here instead of at every pod
# start. These options are the build-time options of the chart in shp-gitops; change them together.
FROM keycloak AS optimized
RUN /opt/keycloak/bin/kc.sh build --db=postgres --health-enabled=true --metrics-enabled=true --http-relative-path=/idp --cache=ispn

# Default target (local development and tests, `start-dev`): the plain image. It must stay the last stage.
FROM keycloak
