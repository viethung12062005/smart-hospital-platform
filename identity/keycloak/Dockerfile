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

# OS package fixes for the ubi9-micro base (no package manager inside it): a UBI9 stage upgrades glibc and sqlite-libs in a copy of
# the base root file system, then only the files of those packages and the rpm database go back onto the base. Files the
# packages own but do not install here (docs, locales, ghost files) are skipped. Drop this stage when the pinned base above already carries glibc >= 2.34-290.el9_9.3 and sqlite-libs >= 3.34.1-13.el9_9.
FROM registry.access.redhat.com/ubi9/ubi:latest@sha256:a4b526ded4838f37fb5a3dc14ff242e61444b765ca261caf7ce8a40061f476d5 AS os-patch
SHELL ["/bin/bash", "-o", "pipefail", "-c"]
COPY --from=kc-base / /rootfs
RUN dnf -y --installroot=/rootfs --releasever=9 --setopt=install_weak_deps=0 --setopt=tsflags=nodocs upgrade 'glibc*' sqlite-libs \
 && dnf -y --installroot=/rootfs clean all \
 && mkdir /patch \
 && mapfile -t pkgs < <(rpm --root /rootfs -qa 'glibc*' sqlite-libs) \
 && rpm --root /rootfs -ql "${pkgs[@]}" | sort -u > /owned \
 && while IFS= read -r f; do if [[ -e "/rootfs$f" || -L "/rootfs$f" ]]; then echo "$f"; fi; done < /owned > /files \
 && test -s /files \
 && echo /var/lib/rpm >> /files \
 && sed -i 's|^/||' /files \
 && tar -C /rootfs -cf - --no-recursion -T /files | tar -C /patch -xf - \
 && tar -C /rootfs -cf - var/lib/rpm | tar -C /patch -xf -

FROM kc-base AS keycloak
COPY --from=os-patch /patch/ /
COPY --from=build /src/identity/keycloak/target/shp-keycloak.jar /opt/keycloak/providers/shp-keycloak.jar

# Cluster image (`--target optimized`, started with `start --optimized`): the Quarkus build runs here instead of at every pod
# start. These options are the build-time options of the chart in shp-gitops; change them together.
FROM keycloak AS optimized
RUN /opt/keycloak/bin/kc.sh build --db=postgres --health-enabled=true --metrics-enabled=true --http-relative-path=/idp --cache=ispn

# Default target (local development and tests, `start-dev`): the plain image. It must stay the last stage.
FROM keycloak
