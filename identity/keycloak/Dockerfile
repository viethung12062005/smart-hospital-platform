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

FROM quay.io/keycloak/keycloak:26.8.3@sha256:d4b6ba7b426d96b94d4b47d631d6eaa435c86a4857785491522aec92c51bc222 AS keycloak
COPY --from=build /src/identity/keycloak/target/shp-keycloak.jar /opt/keycloak/providers/shp-keycloak.jar

# Cluster image (`--target optimized`, started with `start --optimized`): the Quarkus build runs here instead of at every pod
# start. These options are the build-time options of the chart in shp-gitops; change them together.
FROM keycloak AS optimized
RUN /opt/keycloak/bin/kc.sh build --db=postgres --health-enabled=true --metrics-enabled=true --http-relative-path=/idp --cache=ispn

# Default target (local development and tests, `start-dev`): the plain image. It must stay the last stage.
FROM keycloak
