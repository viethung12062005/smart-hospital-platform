#!/usr/bin/env bash
# Stop the SHP cluster cleanly so another system (for example LearnGuard) can use the VM.
# Acts only on cluster "shp" (k3d-shp-* objects). No OCI calls, no docker stop of other names, no prune.
# Usage: shp-down.sh [--no-backup] [--plan]
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=lib.sh
# shellcheck source=lib.sh disable=SC1091
source "${HERE}/lib.sh"

BACKUP=1
for arg in "$@"; do
  case "${arg}" in
    --no-backup) BACKUP=0 ;;
    --plan) export SHP_PLAN=1 ;;
    *) die "unknown argument ${arg}" ;;
  esac
done

# namespace/statefulset pairs scaled to zero so each flushes. Override with SHP_STATEFUL.
STATEFUL="${SHP_STATEFUL:-data/postgresql-scheduling data/postgresql-keycloak data/mongodb data/rabbitmq data/opensearch}"
# CronJobs of the shp-gitops chart platform/charts/shp-backups (namespace/name). A job disabled there is skipped.
BACKUP_CRONJOBS="${SHP_BACKUP_CRONJOBS:-data/backup-postgres-scheduling data/backup-postgres-keycloak data/backup-mongodb data/backup-rabbitmq data/backup-keycloak-realm}"
ARGO_NS="${SHP_ARGO_NS:-argocd}"
ARGO_CONTROLLER="${SHP_ARGO_CONTROLLER:-argocd-application-controller}"

start="$(date +%s)"
cluster_exists || die "cluster ${SHP_CLUSTER} does not exist"
SHP_CTX="${SHP_KUBE_CONTEXT:-${SHP_PREFIX}}"
kc() { kubectl --context "${SHP_CTX}" "$@"; }

# 1. backup age
log "last local backup age: $(find "${SHP_ROOT}/backup" -type f -printf '%T@\n' 2>/dev/null | sort -n | tail -n 1 | awk -v now="$(date +%s)" 'NF {printf "%d min", (now-$1)/60; found=1} END {if (!found) printf "none"}')"

# 2. backup jobs, one at a time (each CronJob allows 540 s)
if [[ "${BACKUP}" == "1" ]]; then
  found=0
  for item in ${BACKUP_CRONJOBS}; do
    ns="${item%%/*}"
    cj="${item##*/}"
    if ! kc -n "${ns}" get cronjob "${cj}" >/dev/null 2>&1; then
      log "backup cronjob ${item} not found; skipping"
      continue
    fi
    found=$((found + 1))
    job="${cj}-down-$(date +%s)"
    run kc -n "${ns}" create job "${job}" --from="cronjob/${cj}"
    run kc -n "${ns}" wait --for=condition=complete "job/${job}" --timeout=600s
  done
  if [[ "${found}" -eq 0 ]]; then
    log "WARNING: no backup cronjob found; stopping without a new backup (is shp-backups configured?)"
  fi
else
  log "backup skipped by --no-backup"
fi

# 3. suspend Argo CD, scale stateful stores to zero (remember replicas)
if kc -n "${ARGO_NS}" get statefulset "${ARGO_CONTROLLER}" >/dev/null 2>&1; then
  run kc -n "${ARGO_NS}" scale statefulset "${ARGO_CONTROLLER}" --replicas=0
fi
for item in ${STATEFUL}; do
  ns="${item%%/*}"
  name="${item##*/}"
  if ! kc -n "${ns}" get statefulset "${name}" >/dev/null 2>&1; then
    log "statefulset ${item} not found; skipping"
    continue
  fi
  replicas="$(kc -n "${ns}" get statefulset "${name}" -o jsonpath='{.spec.replicas}')"
  if [[ "${replicas}" != "0" ]]; then
    run kc -n "${ns}" annotate statefulset "${name}" "shp.io/replicas-before=${replicas}" --overwrite
    run kc -n "${ns}" scale statefulset "${name}" --replicas=0
  fi
  run kc -n "${ns}" rollout status statefulset "${name}" --timeout=300s
done

# 4. stop the cluster
run k3d cluster stop "${SHP_CLUSTER}"
for port in 80 443; do
  if [[ "${SHP_PLAN}" != "1" ]] && port_held_by_other "${port}"; then
    die "port ${port} still held after stop: $(port_holder "${port}")"
  fi
done
log "stopped in $(($(date +%s) - start)) s; memory now: $(free -m | awk '/Mem:/ {print $7" MB available"}')"
