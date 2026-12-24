# syntax=docker/dockerfile:1
# Keycloak with the SHP login theme and extensions (IAM-03, ADR-0017). Build context = repo root:
#   docker build -f identity/keycloak/Dockerfile .
# The base is the Keycloak version every environment runs (docs/04-devops/keycloak.md), pinned by the digest of the 26.8.4
# release image. The provider JAR is only copied: `start` (cluster) and `start-dev` (local) run the Quarkus build themselves,
# as they do with the stock image.
FROM mirror.gcr.io/library/maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY . .
RUN --mount=type=cache,target=/root/.m2 mvn -B -q -pl identity/keycloak -am package -DskipTests -Dspotless.check.skip=true -Djacoco.skip=true

# No OS package stage: the 26.8.4 base already carries glibc 2.34-290.el9_9.3, sqlite-libs 3.34.1-13.el9_9, nspr 4.39.0-8.el9_8
# and nss 3.124.0-8.el9_8 (checked in the base's rpmdb). The earlier patch stage (CVE-2026-149235, nspr and nss) was dropped
# because it is no longer needed. Re-add it only if a newer pin is needed before a new base ships the fix.
FROM quay.io/keycloak/keycloak:26.8.4@sha256:d6fa62cdbf02f731d58ecc23d26dc90d3696a7bd839d6452189ad19b454bb165 AS keycloak
COPY --from=build /src/identity/keycloak/target/shp-keycloak.jar /opt/keycloak/providers/shp-keycloak.jar

# Cluster image (`--target optimized`, started with `start --optimized`): the Quarkus build runs here instead of at every pod
# start. These options are the build-time options of the chart in shp-gitops; change them together.
FROM keycloak AS optimized
RUN /opt/keycloak/bin/kc.sh build --db=postgres --health-enabled=true --metrics-enabled=true --http-relative-path=/idp --cache=ispn

# Default target (local development and tests, `start-dev`): the plain image. It must stay the last stage.
FROM keycloak
