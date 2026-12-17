#!/usr/bin/env bash
# Start (or create) the SHP cluster. Acts only on cluster "shp" (k3d-shp-* objects).
# Usage: shp-up.sh [--plan]
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=lib.sh
# shellcheck source=lib.sh disable=SC1091
source "${HERE}/lib.sh"

for arg in "$@"; do
  case "${arg}" in
    --plan) export SHP_PLAN=1 ;;
    *) die "unknown argument ${arg}" ;;
  esac
done

STATEFUL="${SHP_STATEFUL:-data/postgresql-scheduling data/postgresql-keycloak data/mongodb data/rabbitmq data/opensearch}"
ARGO_NS="${SHP_ARGO_NS:-argocd}"
ARGO_CONTROLLER="${SHP_ARGO_CONTROLLER:-argocd-application-controller}"
SHP_CTX="${SHP_KUBE_CONTEXT:-${SHP_PREFIX}}"
kc() { kubectl --context "${SHP_CTX}" "$@"; }

start="$(date +%s)"

# 1. ports
require_ports_free

# 2. create or start
if cluster_exists; then
  run k3d cluster start "${SHP_CLUSTER}" --wait --timeout 300s
else
  log "cluster ${SHP_CLUSTER} does not exist: running the install"
  run "${HERE}/install-k3d.sh"
fi

# 3. restore stateful stores, then re-enable Argo CD, wait for applications
for item in ${STATEFUL}; do
  ns="${item%%/*}"
  name="${item##*/}"
  if [[ "${SHP_PLAN}" == "1" ]]; then
    log "+ scale ${item} back to its recorded replicas"
    continue
  fi
  before="$(kc -n "${ns}" get statefulset "${name}" -o jsonpath='{.metadata.annotations.shp\.io/replicas-before}' 2>/dev/null || true)"
  if [[ -n "${before}" ]]; then
    run kc -n "${ns}" scale statefulset "${name}" --replicas="${before}"
    run kc -n "${ns}" annotate statefulset "${name}" shp.io/replicas-before-
  fi
done
if [[ "${SHP_PLAN}" == "1" ]] || kc -n "${ARGO_NS}" get statefulset "${ARGO_CONTROLLER}" >/dev/null 2>&1; then
  run kc -n "${ARGO_NS}" scale statefulset "${ARGO_CONTROLLER}" --replicas=1
fi
if [[ "${SHP_PLAN}" != "1" ]] && kc get crd applications.argoproj.io >/dev/null 2>&1; then
  run kc -n "${ARGO_NS}" wait --for=jsonpath='{.status.health.status}'=Healthy applications --all --timeout=600s
fi

# smoke test: the gateway answers on 443 (404 is fine before routes exist)
if [[ "${SHP_PLAN}" != "1" ]]; then
  curl -ksS -o /dev/null https://127.0.0.1 || die "smoke test failed: https://127.0.0.1 does not answer"
fi

# 4. time
log "up in $(($(date +%s) - start)) s (target under 600 s, estimated)"
