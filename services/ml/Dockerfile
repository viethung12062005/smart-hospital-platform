# syntax=docker/dockerfile:1
FROM mirror.gcr.io/library/python:3.15-slim AS build
WORKDIR /src
COPY pyproject.toml ./
COPY src/ src/
RUN pip install --no-cache-dir --prefix=/install .

FROM mirror.gcr.io/library/python:3.15-slim
RUN useradd --uid 10001 --no-create-home app
# lightgbm's wheel links libgomp dynamically; python:*-slim does not ship it, so importing lightgbm fails at startup.
# Pin the version (hadolint DL3008); when the base image changes, refresh it with `apt-cache policy <package>`.
# zlib1g: patches CVE-2026-76844 and CVE-2026-85091 (HIGH) that the base image does not have yet; the image scan blocks HIGH findings that have a fix.
# openssl (CVE-2026-107494, CVE-2026-124709) and libzstd1 (CVE-2026-124851): upgraded here because no published
# python:3.15-slim image carried the fixes on 2026-12-05. Drop these pins once the base image ships them.
# libc-bin and libc6 fix CVE-2026-136270; drop these pins when the base image ships the fix.
# passwd and login.defs: fix CVE-2026-150246 (HIGH, shadow-utils); drop these pins when the base image ships the fix.
RUN apt-get update && apt-get install -y --no-install-recommends libgomp1=14.2.0-19 zlib1g=1:1.3.dfsg+really1.3.1-1+deb13u1 \
    libssl3t64=3.5.10-1~deb13u1 openssl=3.5.10-1~deb13u1 openssl-provider-legacy=3.5.10-1~deb13u1 libzstd1=1.5.7+dfsg-1+deb13u1 \
    libc-bin=2.41-12+deb13u6 libc6=2.41-12+deb13u6 \
    passwd=1:4.17.5-0+deb13u1 login.defs=1:4.17.5-0+deb13u1 \
    && rm -rf /var/lib/apt/lists/*
# pip/setuptools are not needed at runtime and their vendored libs (urllib3, msgpack) carry unpatched CVEs: remove them.
RUN pip uninstall -y pip setuptools wheel
COPY --from=build /install /usr/local
USER 10001
EXPOSE 8080
# Shutdown budget: the chart gives the pod a 10 s preStop sleep and a 60 s grace period. uvicorn waits at most 20 s for
# in-flight requests after SIGTERM, then runs the lifespan shutdown; the rest of the grace period covers that step.
ENTRYPOINT ["uvicorn", "shp_ml.main:app", "--host", "0.0.0.0", "--port", "8080", "--timeout-graceful-shutdown", "20"]
