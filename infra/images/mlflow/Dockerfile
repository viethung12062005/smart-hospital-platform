# syntax=docker/dockerfile:1
# MLflow tracking server and model registry (CIT-15, ADR-0026): PostgreSQL backend store, S3-compatible artifact store.
# Build context = this directory. Connection settings are given at run time, never baked in.
FROM mirror.gcr.io/library/python:3.12-slim@sha256:5b5fe805d367f8f5a359ded6ab2652b7f9a206453ee6ee789c0045ba6ec15016 AS build
# requirements.txt is the hashed lock generated from requirements.in: every package, transitive ones included, is pinned
# and verified, and only wheels are accepted (no source builds).
COPY requirements.txt /tmp/requirements.txt
RUN pip install --no-cache-dir --require-hashes --only-binary=:all: --no-deps --prefix=/install -r /tmp/requirements.txt

FROM mirror.gcr.io/library/python:3.12-slim@sha256:5b5fe805d367f8f5a359ded6ab2652b7f9a206453ee6ee789c0045ba6ec15016
# Fixed OS packages the pinned base does not carry yet (the image scan blocks HIGH findings that have a fix).
# pip/setuptools/wheel are removed: not needed to serve, and their vendored libraries carry CVEs.
# hadolint ignore=DL3005
RUN apt-get update && apt-get upgrade -y --no-install-recommends && rm -rf /var/lib/apt/lists/* \
    && pip uninstall -y pip setuptools wheel \
    && useradd --uid 10001 --create-home app
COPY --from=build /install /usr/local
USER 10001
WORKDIR /home/app
EXPOSE 5000
HEALTHCHECK --interval=30s --timeout=5s --start-period=60s \
    CMD ["python", "-c", "import urllib.request; urllib.request.urlopen('http://127.0.0.1:5000/health', timeout=4)"]
ENTRYPOINT ["mlflow"]
CMD ["server", "--host", "0.0.0.0", "--port", "5000"]
