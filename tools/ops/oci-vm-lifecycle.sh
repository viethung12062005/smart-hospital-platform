#!/usr/bin/env bash
# VM-side lifecycle manager for Smart Hospital Platform (SHP) on OCI Ampere A1.
# Executed as shpops (via tools/ops/oci-run-cmd.sh from GitHub Actions or directly via SSH).
#
# Usage:
#   oci-vm-lifecycle.sh [--dry-run] <subcommand> [options]
#   oci-vm-lifecycle.sh --self-test
set -euo pipefail

SHP_SRC_DIR="${SHP_SRC_DIR:-/opt/shp/src/smart-hospital-platform}"
SHP_GITOPS_DIR="${SHP_GITOPS_DIR:-/opt/shp/src/shp-gitops}"
SHP_REPO_URL="${SHP_REPO_URL:-https://github.com/viethung12062005/smart-hospital-platform.git}"
SHP_GITOPS_REPO="${SHP_GITOPS_REPO:-https://github.com/viethung12062005/shp-gitops.git}"
SHP_REF="${SHP_REF:-main}"
SHP_GITOPS_REF="${SHP_GITOPS_REF:-main}"
SHP_PUBLIC_HOST="${SHP_PUBLIC_HOST:-}"
SHP_DRY_RUN="${SHP_DRY_RUN:-0}"
SHP_KUBE_CONTEXT="${SHP_KUBE_CONTEXT:-k3d-shp}"
SHP_ARGO_NS="${SHP_ARGO_NS:-argocd}"
SHP_ARGO_CONTROLLER="${SHP_ARGO_CONTROLLER:-argocd-application-controller}"
SHP_APPS_NS="${SHP_APPS_NS:-shp-apps}"

ALLOWED_APPS="all gateway clinical scheduling document notification audit ai ml web"
ALLOWED_NAMESPACES="shp-apps data shp-iam monitoring argocd external-secrets"
BACKUP_CRONJOBS="backup-postgres-scheduling backup-postgres-keycloak backup-mongodb"

log() {
  printf '[shp-lifecycle] %s\n' "$*"
}

die() {
  printf '[shp-lifecycle] ERROR: %s\n' "$*" >&2
  exit 1
}

run_cmd() {
  log "+ $*"
  if [[ "${SHP_DRY_RUN}" == "1" ]]; then
    return 0
  fi
  "$@"
}

ensure_shpops_kubeconfig() {
  local force=0
  if [[ "${1:-}" == "--force" ]]; then
    force=1
  fi
  if [[ "${force}" == "1" ]] || ! kubectl --kubeconfig="${HOME}/.kube/config" config get-contexts -o name 2>/dev/null | grep -Fxq "${SHP_KUBE_CONTEXT}"; then
    install -d -m 0700 "${HOME}/.kube"
    # Write as shpops, with restrictive permissions.
    (umask 077; sudo k3d kubeconfig get shp | tee "${HOME}/.kube/config" >/dev/null)
    chmod 0600 "${HOME}/.kube/config"
  fi
}

require_cluster_reachable() {
  ensure_shpops_kubeconfig
  kc cluster-info --request-timeout=15s >/dev/null || die "Cluster is unreachable"
}

kc() {
  ensure_shpops_kubeconfig
  kubectl --context "${SHP_KUBE_CONTEXT}" "$@"
}

usage() {
  cat <<'EOF'
Usage:
  oci-vm-lifecycle.sh [--dry-run] <subcommand> [options]
  oci-vm-lifecycle.sh --self-test

Subcommands:
  bootstrap
  deploy [--app <all|gateway|clinical|scheduling|document|notification|audit|ai|ml|web>]
  status
  logs [--namespace <ns>] [--service <name>] [--tail <n>]
  backup-now
  smoke-test
  start
  stop-apps
  stop-cluster [--no-backup]
  cleanup --scope <docker-prune|apps-only|cluster-keep-data|cluster-purge-all> [--confirm <token>]

Global options:
  --dry-run      Print planned actions without mutating the VM or cluster
  --self-test    Run offline unit tests (no Docker/k3d/kubectl required)
  -h, --help     Show this help message
EOF
}

in_list() {
  local needle="$1"
  local haystack="$2"
  local item
  for item in ${haystack}; do
    if [[ "${item}" == "${needle}" ]]; then
      return 0
    fi
  done
  return 1
}

ensure_srv_shp_bind_mount() {
  if [[ "${SHP_DRY_RUN}" == "1" ]]; then
    log "[dry-run] ensure_srv_shp_bind_mount: if /opt/shp is mounted and /srv/shp is not, create /opt/shp/k3d/{k3s-server,containerd,storage,backup} and /srv/shp, bind-mount /opt/shp/k3d -> /srv/shp, and persist in /etc/fstab"
    return 0
  fi

  if mountpoint -q /opt/shp && ! mountpoint -q /srv/shp; then
    [[ ! -d /srv/shp || -z "$(sudo ls -A /srv/shp)" ]] || die "Refusing to mount over existing /srv/shp data"
    log "binding /opt/shp/k3d onto /srv/shp"
    sudo install -d -m 0755 /opt/shp/k3d /srv/shp
    local sub
    for sub in k3s-server containerd storage backup; do
      sudo install -d -m 0700 "/opt/shp/k3d/${sub}"
    done
    sudo mount --bind /opt/shp/k3d /srv/shp
    if ! grep -qE '^/opt/shp/k3d[[:space:]]+/srv/shp[[:space:]]' /etc/fstab; then
      printf '/opt/shp/k3d /srv/shp none bind,nofail,x-systemd.requires-mounts-for=/opt/shp 0 0\n' | sudo tee -a /etc/fstab >/dev/null
    fi
  else
    log "bind-mount check: /srv/shp already mounted or /opt/shp is not a separate mountpoint"
  fi
}

sync_git_repo() {
  local url="$1"
  local dir="$2"
  local ref="$3"

  if [[ "${SHP_DRY_RUN}" == "1" ]]; then
    log "[dry-run] sync git repo ${url} -> ${dir} (ref=${ref})"
    return 0
  fi

  mkdir -p "$(dirname "${dir}")"
  if [[ -d "${dir}/.git" ]]; then
    log "updating ${dir} to ${ref}"
    git -C "${dir}" fetch origin "${ref}" --depth 1
  else
    git init "${dir}"
    git -C "${dir}" remote add origin "${url}"
    git -C "${dir}" fetch origin "${ref}" --depth 1
  fi
  git -C "${dir}" checkout -B "${ref}" FETCH_HEAD
}

cmd_bootstrap() {
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --dry-run) SHP_DRY_RUN=1; shift ;;
      *) die "bootstrap: unknown argument '$1'" ;;
    esac
  done

  run_cmd mkdir -p /opt/shp/logs /opt/shp/src
  ensure_srv_shp_bind_mount

  sync_git_repo "${SHP_REPO_URL}" "${SHP_SRC_DIR}" "${SHP_REF}"
  sync_git_repo "${SHP_GITOPS_REPO}" "${SHP_GITOPS_DIR}" "${SHP_GITOPS_REF}"

  local install_script="${SHP_SRC_DIR}/infra/bootstrap/install-k3d.sh"
  if [[ "${SHP_DRY_RUN}" == "1" ]]; then
    log "[dry-run] sudo SHP_GITOPS_DIR=${SHP_GITOPS_DIR} SHP_GITOPS_REPO=${SHP_GITOPS_REPO} SHP_GITOPS_REF=${SHP_GITOPS_REF} ${install_script} --plan"
    return 0
  fi

  [[ -x "${install_script}" ]] || die "bootstrap script not found or not executable: ${install_script}"
  sudo SHP_GITOPS_DIR="${SHP_GITOPS_DIR}" SHP_GITOPS_REPO="${SHP_GITOPS_REPO}" SHP_GITOPS_REF="${SHP_GITOPS_REF}" \
    "${install_script}"
  ensure_shpops_kubeconfig --force

  printf '\n### Argo CD Applications\n\n'
  kc -n "${SHP_ARGO_NS}" get applications.argoproj.io \
    -o custom-columns='NAME:.metadata.name,SYNC:.status.sync.status,HEALTH:.status.health.status' 2>/dev/null \
    || log "Argo CD applications not ready yet"

  printf '\n### ExternalSecrets\n\n'
  kc get externalsecrets.external-secrets.io -A --no-headers 2>/dev/null \
    | awk 'BEGIN{t=0;ok=0} {t++; if($0 ~ /SecretSynced/) ok++} END{printf "Total: %d, Synced: %d, Pending/Error: %d\n", t, ok, t-ok}' \
    || log "ExternalSecrets CRD not ready yet"
}

cmd_deploy() {
  local target_app="all"
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --app)
        [[ $# -ge 2 ]] || die "deploy: --app requires a value"
        target_app="$2"
        shift 2
        ;;
      --dry-run) SHP_DRY_RUN=1; shift ;;
      *) die "deploy: unknown argument '$1'" ;;
    esac
  done

  in_list "${target_app}" "${ALLOWED_APPS}" || die "deploy: invalid --app '${target_app}' (allowed: ${ALLOWED_APPS})"

  if [[ "${SHP_DRY_RUN}" != "1" ]]; then require_cluster_reachable; fi
  sync_git_repo "${SHP_GITOPS_REPO}" "${SHP_GITOPS_DIR}" "${SHP_GITOPS_REF}"

  if [[ "${SHP_DRY_RUN}" == "1" ]]; then
    log "[dry-run] trigger Argo CD hard-refresh for target_app=${target_app}"
    log "[dry-run] wait up to 300s for Deployment readiness in namespace ${SHP_APPS_NS}"
    if [[ -n "${SHP_PUBLIC_HOST}" ]]; then
      log "[dry-run] run smoke-test against https://${SHP_PUBLIC_HOST}"
    fi
    return 0
  fi

  local app name expected_rev deadline sync_status health_status refresh_ann revs
  expected_rev="$(git -C "${SHP_GITOPS_DIR}" rev-parse HEAD)"
  local targets=()
  if [[ "${target_app}" == all ]]; then
    targets=(root-oci gateway clinical scheduling document notification audit ai ml web)
  else
    targets=("${target_app}")
  fi
  deadline=$((SECONDS + 300))
  for app in "${targets[@]}"; do
    name="${app}"
    if kc -n "${SHP_ARGO_NS}" get application "shp-${app}" >/dev/null 2>&1; then
      name="shp-${app}"
    fi
    kc -n "${SHP_ARGO_NS}" annotate application "${name}" argocd.argoproj.io/refresh=hard --overwrite
    while :; do
      IFS='|' read -r sync_status health_status refresh_ann revs <<< "$(
        kc -n "${SHP_ARGO_NS}" get application "${name}" \
          -o jsonpath='{.status.sync.status}|{.status.health.status}|{.metadata.annotations.argocd\.argoproj\.io/refresh}|{.status.sync.revision} {.status.sync.revisions[*]}'
      )"
      if [[ "${sync_status}" == "Synced" && "${health_status}" == "Healthy" && -z "${refresh_ann}" ]] \
        && { [[ -z "${expected_rev}" ]] || [[ " ${revs} " == *" ${expected_rev}"* ]]; }; then
        break
      fi
      (( SECONDS < deadline )) || die "Application ${name} did not sync to ${expected_rev} (sync=${sync_status}, health=${health_status}, revs=${revs})"
      sleep 5
    done
  done

  if [[ -n "${SHP_PUBLIC_HOST}" ]]; then
    cmd_smoke_test
  fi
}

cmd_status() {
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --dry-run) SHP_DRY_RUN=1; shift ;;
      *) die "status: unknown argument '$1'" ;;
    esac
  done

  if [[ "${SHP_DRY_RUN}" == "1" ]]; then
    log "[dry-run] collect host resources, Docker/k3d status, Argo CD Applications, ExternalSecrets, workloads, and public endpoints"
    return 0
  fi

  printf '## SHP OCI VM Status Report (%s)\n\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"

  printf '### 1. Host Resources\n\n```text\n'
  printf 'Uptime: %s\n' "$(uptime)"
  printf '\nMemory & Swap:\n'
  free -h
  printf '\nDisk:\n'
  df -h / /opt/shp /srv/shp 2>/dev/null || df -h /
  printf '\nk3d clusters:\n'
  k3d cluster list 2>/dev/null || echo "k3d not available or cluster stopped"
  printf '```\n\n'

  printf '### 2. Argo CD Applications\n\n'
  if kc -n "${SHP_ARGO_NS}" get applications.argoproj.io >/dev/null 2>&1; then
    printf '| NAME | SYNC | HEALTH |\n|---|---|---|\n'
    kc -n "${SHP_ARGO_NS}" get applications.argoproj.io \
      -o jsonpath='{range .items[*]}| {.metadata.name} | {.status.sync.status} | {.status.health.status} |{"\n"}{end}'
  else
    printf '_Argo CD unreachable or not installed._\n'
  fi
  printf '\n'

  printf '### 3. ExternalSecrets Summary\n\n'
  if kc get externalsecrets.external-secrets.io -A >/dev/null 2>&1; then
    local es_total es_non_synced
    es_total="$(kc get externalsecrets.external-secrets.io -A --no-headers 2>/dev/null | wc -l | tr -dc '0-9')"
    es_non_synced="$(kc get externalsecrets.external-secrets.io -A --no-headers 2>/dev/null | grep -cv 'SecretSynced' || true)"
    printf -- '- Total ExternalSecrets: **%s**\n- Non-Synced: **%s**\n\n' "${es_total}" "${es_non_synced}"
    if [[ "${es_non_synced}" -gt 0 ]]; then
      printf '```text\n'
      kc get externalsecrets.external-secrets.io -A --no-headers 2>/dev/null | grep -v 'SecretSynced' || true
      printf '```\n\n'
    fi
  else
    printf '_ExternalSecrets unreachable or not installed._\n\n'
  fi

  printf '### 4. Cluster Workloads\n\n'
  local ns
  for ns in ${ALLOWED_NAMESPACES}; do
    if kc get namespace "${ns}" >/dev/null 2>&1; then
      local bad_pods
      bad_pods="$(kc -n "${ns}" get pods --no-headers 2>/dev/null | awk '$3 != "Running" && $3 != "Completed" && $3 != "Succeeded"' || true)"
      # shellcheck disable=SC2016
      printf '#### Namespace `%s`\n\n```text\n' "${ns}"
      kc -n "${ns}" get deployments,statefulsets --no-headers 2>/dev/null || true
      if [[ -n "${bad_pods}" ]]; then
        printf '\nNon-Running/Non-Succeeded pods:\n%s\n' "${bad_pods}"
      else
        printf '\nAll pods Running/Succeeded.\n'
      fi
      printf '```\n\n'
    fi
  done

  if [[ -n "${SHP_PUBLIC_HOST}" ]]; then
    # shellcheck disable=SC2016
    printf '### 5. Public Endpoints (`%s`)\n\n' "${SHP_PUBLIC_HOST}"
    local hz_code oidc_code tls_end
    hz_code="$(curl -sS -o /dev/null -w '%{http_code}' --max-time 15 "https://${SHP_PUBLIC_HOST}/healthz" || echo "ERR")"
    oidc_code="$(curl -sS -o /dev/null -w '%{http_code}' --max-time 15 "https://${SHP_PUBLIC_HOST}/idp/realms/shp/.well-known/openid-configuration" || echo "ERR")"
    tls_end="$(timeout 15 openssl s_client -connect "${SHP_PUBLIC_HOST}:443" -servername "${SHP_PUBLIC_HOST}" </dev/null 2>/dev/null \
      | openssl x509 -noout -enddate 2>/dev/null || echo "unknown")"
    # shellcheck disable=SC2016
    printf -- '- `/healthz`: HTTP `%s`\n' "${hz_code}"
    # shellcheck disable=SC2016
    printf -- '- OIDC discovery: HTTP `%s`\n' "${oidc_code}"
    # shellcheck disable=SC2016
    printf -- '- TLS cert expiry: `%s`\n' "${tls_end}"
  fi
}

redact_logs() {
  sed -E \
    -e 's/(Bearer |password=|passwd=|token=|access_token=|refresh_token=|secret=|api_key=|apiKey=|authorization=)[^[:space:]"]+/\1[REDACTED]/gi' \
    -e 's/"(password|passwd|token|access_token|refresh_token|secret|api_key|apiKey|authorization)"[[:space:]]*:[[:space:]]*"[^"]*"/"\1":"[REDACTED]"/gi'
}

cmd_logs() {
  local ns="${SHP_APPS_NS}"
  local service=""
  local tail_lines="120"

  while [[ $# -gt 0 ]]; do
    case "$1" in
      --namespace)
        [[ $# -ge 2 ]] || die "logs: --namespace requires a value"
        ns="$2"
        shift 2
        ;;
      --service)
        [[ $# -ge 2 ]] || die "logs: --service requires a value"
        service="$2"
        shift 2
        ;;
      --tail)
        [[ $# -ge 2 ]] || die "logs: --tail requires a value"
        tail_lines="$2"
        shift 2
        ;;
      --dry-run) SHP_DRY_RUN=1; shift ;;
      *) die "logs: unknown argument '$1'" ;;
    esac
  done

  in_list "${ns}" "${ALLOWED_NAMESPACES}" || die "logs: invalid --namespace '${ns}' (allowed: ${ALLOWED_NAMESPACES})"
  if ! [[ "${tail_lines}" =~ ^[0-9]+$ ]] || [[ "${tail_lines}" -le 0 ]]; then
    die "logs: --tail must be a positive integer"
  fi
  if [[ -n "${service}" ]] && ! [[ "${service}" =~ ^[a-z0-9][a-z0-9._-]*$ ]]; then
    die "logs: invalid --service '${service}'"
  fi

  if [[ "${SHP_DRY_RUN}" == "1" ]]; then
    log "[dry-run] fetch last ${tail_lines} log lines and Warning events from namespace=${ns} service=${service:-<all>}"
    return 0
  fi

  require_cluster_reachable
  printf '## Logs (namespace=%s, service=%s, tail=%s)\n\n' "${ns}" "${service:-all}" "${tail_lines}"
  if [[ -n "${service}" ]]; then
    local pods
    pods="$(kc -n "${ns}" get pods -o jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}' 2>/dev/null | grep -F -- "${service}" || true)"
    if [[ -z "${pods}" ]]; then
      log "no pods matching '${service}' in namespace ${ns}"
    else
      local pod
      for pod in ${pods}; do
        # shellcheck disable=SC2016
        printf '### Pod `%s`\n\n```text\n' "${pod}"
        (kc -n "${ns}" logs "${pod}" --tail="${tail_lines}" --all-containers=true 2>&1 || true) | redact_logs
        printf '```\n\n'
      done
    fi
  else
    printf '### Recent Pod Logs\n\n```text\n'
    (kc -n "${ns}" logs --selector='app.kubernetes.io/part-of=shp' --tail="${tail_lines}" --prefix=true --all-containers=true 2>/dev/null \
      || kc -n "${ns}" get pods -o wide 2>&1 || true) | redact_logs
    printf '```\n\n'
  fi

  # shellcheck disable=SC2016
  printf '### Recent Warning Events (`%s`)\n\n```text\n' "${ns}"
  (kc -n "${ns}" get events --field-selector type=Warning --sort-by=.lastTimestamp 2>/dev/null | tail -n 40 || true) | redact_logs
  printf '```\n'
}

cmd_backup_now() {
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --dry-run) SHP_DRY_RUN=1; shift ;;
      *) die "backup-now: unknown argument '$1'" ;;
    esac
  done

  if [[ "${SHP_DRY_RUN}" == "1" ]]; then
    log "[dry-run] trigger on-demand Jobs from CronJobs in namespace data: ${BACKUP_CRONJOBS}"
    return 0
  fi

  require_cluster_reachable
  local triggered=0 cj job ts
  ts="$(date -u +%Y%m%d%H%M%S)"
  for cj in ${BACKUP_CRONJOBS}; do
    if ! kc -n data get cronjob "${cj}" >/dev/null 2>&1; then
      log "backup cronjob data/${cj} not found; skipping"
      continue
    fi
    triggered=$((triggered + 1))
    job="${cj}-manual-${ts}"
    log "creating job data/${job} from cronjob/${cj}"
    kc -n data create job "${job}" --from="cronjob/${cj}"
    kc -n data wait --for=condition=complete "job/${job}" --timeout=600s
    log "job data/${job} completed"
  done

  if [[ "${triggered}" -eq 0 ]]; then
    die "no backup CronJobs found in namespace data (${BACKUP_CRONJOBS})"
  fi
  log "completed ${triggered} on-demand backup job(s)"
}

cmd_smoke_test() {
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --dry-run) SHP_DRY_RUN=1; shift ;;
      *) die "smoke-test: unknown argument '$1'" ;;
    esac
  done

  if [[ "${SHP_DRY_RUN}" == "1" ]]; then
    log "[dry-run] verify /healthz, OIDC discovery, TLS cert > 14 days (if SHP_PUBLIC_HOST is set), and all Argo CD Applications Synced+Healthy"
    return 0
  fi

  require_cluster_reachable
  local failed=0
  if [[ -n "${SHP_PUBLIC_HOST}" ]]; then
    log "checking https://${SHP_PUBLIC_HOST}/healthz"
    if ! curl -fsS -o /dev/null --max-time 20 "https://${SHP_PUBLIC_HOST}/healthz"; then
      log "FAIL: /healthz probe failed"
      failed=1
    fi

    log "checking https://${SHP_PUBLIC_HOST}/idp/realms/shp/.well-known/openid-configuration"
    if ! curl -fsS -o /dev/null --max-time 20 "https://${SHP_PUBLIC_HOST}/idp/realms/shp/.well-known/openid-configuration"; then
      log "FAIL: OIDC discovery probe failed"
      failed=1
    fi

    log "checking TLS certificate validity (> 14 days)"
    if ! timeout 20 openssl s_client -connect "${SHP_PUBLIC_HOST}:443" -servername "${SHP_PUBLIC_HOST}" </dev/null 2>/dev/null \
      | openssl x509 -noout -checkend $((14 * 24 * 3600)); then
      log "FAIL: TLS certificate invalid or expires within 14 days"
      failed=1
    fi
  else
    log "SHP_PUBLIC_HOST is unset; skipping external HTTPS probes"
  fi

  log "checking Argo CD Applications (Synced + Healthy)"
  local unhealthy
  unhealthy="$(kc -n "${SHP_ARGO_NS}" get applications.argoproj.io \
    -o jsonpath='{range .items[*]}{.metadata.name} {.status.sync.status} {.status.health.status}{"\n"}{end}' \
    | awk '$2 != "Synced" || $3 != "Healthy"')"
  if [[ -n "${unhealthy}" ]]; then
    log "FAIL: non-Synced or non-Healthy Argo CD Applications:"
    printf '%s\n' "${unhealthy}" >&2
    failed=1
  fi

  if [[ "${failed}" -ne 0 ]]; then
    die "smoke-test failed"
  fi
  log "smoke-test PASSED"
}

cmd_start() {
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --dry-run) SHP_DRY_RUN=1; shift ;;
      *) die "start: unknown argument '$1'" ;;
    esac
  done

  local up_script="${SHP_SRC_DIR}/infra/bootstrap/shp-up.sh"
  if [[ "${SHP_DRY_RUN}" == "1" ]]; then
    log "[dry-run] sudo ${up_script} --plan"
    log "[dry-run] trigger Argo CD hard-refresh on root-oci and print status"
    return 0
  fi

  [[ -x "${up_script}" ]] || die "start script not found or not executable: ${up_script}"
  sudo "${up_script}"
  ensure_shpops_kubeconfig --force

  if kc -n "${SHP_ARGO_NS}" get application root-oci >/dev/null 2>&1; then
    kc -n "${SHP_ARGO_NS}" annotate application root-oci argocd.argoproj.io/refresh=hard --overwrite || true
  fi
  cmd_status
}

cmd_stop_apps() {
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --dry-run) SHP_DRY_RUN=1; shift ;;
      *) die "stop-apps: unknown argument '$1'" ;;
    esac
  done

  if [[ "${SHP_DRY_RUN}" == "1" ]]; then
    log "[dry-run] scale statefulset/${SHP_ARGO_CONTROLLER} in ${SHP_ARGO_NS} to 0"
    log "[dry-run] scale all Deployments in namespace ${SHP_APPS_NS} to 0 replicas (preserving data, PVCs, and k3d cluster)"
    return 0
  fi

  require_cluster_reachable
  if kc -n "${SHP_ARGO_NS}" get statefulset "${SHP_ARGO_CONTROLLER}" >/dev/null 2>&1; then
    log "pausing Argo CD controller (${SHP_ARGO_NS}/${SHP_ARGO_CONTROLLER} -> 0)"
    kc -n "${SHP_ARGO_NS}" scale statefulset "${SHP_ARGO_CONTROLLER}" --replicas=0
  fi

  local dep
  local deployments
  deployments="$(kc -n "${SHP_APPS_NS}" get deployments -o name)"
  if [[ -z "${deployments}" ]]; then
    die "stop-apps: no Deployments found in namespace ${SHP_APPS_NS}"
  fi
  for dep in ${deployments}; do
    log "scaling ${dep} to 0"
    kc -n "${SHP_APPS_NS}" scale "${dep}" --replicas=0
  done
  log "apps in ${SHP_APPS_NS} scaled to 0 (data, PVCs, and k3d cluster preserved)"
}

cmd_stop_cluster() {
  local no_backup=0
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --no-backup) no_backup=1; shift ;;
      --dry-run) SHP_DRY_RUN=1; shift ;;
      *) die "stop-cluster: unknown argument '$1'" ;;
    esac
  done

  local down_script="${SHP_SRC_DIR}/infra/bootstrap/shp-down.sh"
  local args=()
  if [[ "${no_backup}" == "1" ]]; then
    args+=(--no-backup)
  fi
  if [[ "${SHP_DRY_RUN}" == "1" ]]; then
    args+=(--plan)
    log "[dry-run] sudo ${down_script} ${args[*]}"
    return 0
  fi

  [[ -x "${down_script}" ]] || die "stop-cluster script not found or not executable: ${down_script}"
  sudo "${down_script}" "${args[@]}"
}

cmd_cleanup() {
  local scope=""
  local confirm=""

  while [[ $# -gt 0 ]]; do
    case "$1" in
      --scope)
        [[ $# -ge 2 ]] || die "cleanup: --scope requires a value"
        scope="$2"
        shift 2
        ;;
      --confirm)
        [[ $# -ge 2 ]] || die "cleanup: --confirm requires a value"
        confirm="$2"
        shift 2
        ;;
      --dry-run) SHP_DRY_RUN=1; shift ;;
      *) die "cleanup: unknown argument '$1'" ;;
    esac
  done

  case "${scope}" in
    docker-prune)
      ;;
    apps-only|cluster-keep-data)
      if [[ "${confirm}" != "CLEANUP-SHP-OCI" ]]; then
        die "cleanup --scope ${scope} requires --confirm CLEANUP-SHP-OCI"
      fi
      ;;
    cluster-purge-all)
      if [[ "${confirm}" != "DESTROY-SHP-OCI" ]]; then
        die "cleanup --scope cluster-purge-all requires --confirm DESTROY-SHP-OCI"
      fi
      ;;
    "")
      die "cleanup: --scope is required (docker-prune|apps-only|cluster-keep-data|cluster-purge-all)"
      ;;
    *)
      die "cleanup: invalid --scope '${scope}'"
      ;;
  esac

  case "${scope}" in
    docker-prune)
      if [[ "${SHP_DRY_RUN}" == "1" ]]; then
        log "[dry-run] delete Evicted/Succeeded pods (if cluster running), run docker image prune -af --filter until=24h and docker builder prune -af"
        return 0
      fi
      if command -v kubectl >/dev/null 2>&1 && kc get nodes >/dev/null 2>&1; then
        log "removing Evicted/Succeeded pods across namespaces"
        kc get pods -A --field-selector=status.phase==Succeeded -o jsonpath='{range .items[*]}{.metadata.namespace} {.metadata.name}{"\n"}{end}' \
          | while read -r pns pname; do
              if [[ -n "${pname}" ]]; then
                kc -n "${pns}" delete pod "${pname}" --ignore-not-found || true
              fi
            done
        kc get pods -A --field-selector=status.phase==Failed -o jsonpath='{range .items[?(@.status.reason=="Evicted")]}{.metadata.namespace} {.metadata.name}{"\n"}{end}' \
          | while read -r pns pname; do
              if [[ -n "${pname}" ]]; then
                kc -n "${pns}" delete pod "${pname}" --ignore-not-found || true
              fi
            done
      fi
      docker image prune -af --filter "until=24h"
      docker builder prune -af
      ;;
    apps-only)
      if [[ "${SHP_DRY_RUN}" == "1" ]]; then
        log "[dry-run] suspend root-oci automated sync, delete ApplicationSet/services and remaining Argo CD Applications targeting ${SHP_APPS_NS}, and verify 0 Deployments remain in ${SHP_APPS_NS} (preserving data, shp-iam, monitoring, PVCs)"
        return 0
      fi
      require_cluster_reachable
      local argo_replicas
      argo_replicas="$(kc -n "${SHP_ARGO_NS}" get statefulset "${SHP_ARGO_CONTROLLER}" -o jsonpath='{.spec.replicas}' 2>/dev/null || echo "0")"
      if [[ "${argo_replicas:-0}" -lt 1 ]]; then
        kc -n "${SHP_ARGO_NS}" scale statefulset "${SHP_ARGO_CONTROLLER}" --replicas=1
      fi
      kc -n "${SHP_ARGO_NS}" rollout status statefulset/"${SHP_ARGO_CONTROLLER}" --timeout=120s

      if kc -n "${SHP_ARGO_NS}" get application root-oci >/dev/null 2>&1; then
        log "suspending automated sync on Application/root-oci"
        kc -n "${SHP_ARGO_NS}" patch application root-oci --type=json \
          -p='[{"op":"remove","path":"/spec/syncPolicy/automated"}]' 2>/dev/null || true
      fi

      log "deleting ApplicationSet/services"
      kc -n "${SHP_ARGO_NS}" delete applicationset services --ignore-not-found --wait=true --timeout=180s

      local remaining_apps app_name
      remaining_apps="$(kc -n "${SHP_ARGO_NS}" get applications.argoproj.io \
        -o jsonpath='{range .items[*]}{.metadata.name} {.spec.destination.namespace}{"\n"}{end}' 2>/dev/null \
        | awk -v ns="${SHP_APPS_NS}" '$2 == ns {print $1}' || true)"
      for app_name in ${remaining_apps}; do
        log "deleting remaining Application/${app_name} targeting ${SHP_APPS_NS}"
        kc -n "${SHP_ARGO_NS}" delete application "${app_name}" --ignore-not-found --wait=true --timeout=120s
      done

      local remaining_deps
      remaining_deps="$(kc -n "${SHP_APPS_NS}" get deployments -o name 2>/dev/null || true)"
      if [[ -n "${remaining_deps}" ]]; then
        die "apps-only cleanup incomplete: Deployments still present in ${SHP_APPS_NS}: ${remaining_deps}"
      fi
      log "apps-only cleanup complete (0 Deployments in ${SHP_APPS_NS}; data, shp-iam, monitoring, and PVCs preserved)"
      ;;
    cluster-keep-data)
      local uninstall_script="${SHP_SRC_DIR}/infra/bootstrap/uninstall-k3d.sh"
      if [[ "${SHP_DRY_RUN}" == "1" ]]; then
        log "[dry-run] sudo ${uninstall_script} --plan (keeps /srv/shp and /opt/shp/k3d)"
        return 0
      fi
      [[ -x "${uninstall_script}" ]] || die "uninstall script not found or not executable: ${uninstall_script}"
      sudo "${uninstall_script}"
      rm -f "${HOME}/.kube/config"
      ;;
    cluster-purge-all)
      local uninstall_script="${SHP_SRC_DIR}/infra/bootstrap/uninstall-k3d.sh"
      if [[ "${SHP_DRY_RUN}" == "1" ]]; then
        log "[dry-run] sudo ${uninstall_script} --plan"
        log "[dry-run] unmount /srv/shp if bind-mounted and remove /opt/shp/k3d (NEVER touching /opt/shp/_learnguard_archive or /opt/shp/backups)"
        return 0
      fi
      [[ -x "${uninstall_script}" ]] || die "uninstall script not found or not executable: ${uninstall_script}"
      sudo "${uninstall_script}"
      rm -f "${HOME}/.kube/config"
      if mountpoint -q /srv/shp; then
        log "unmounting /srv/shp"
        sudo umount /srv/shp
      fi
      local fstab_tmp
      fstab_tmp="$(mktemp)"
      awk '$2 != "/srv/shp"' /etc/fstab > "$fstab_tmp"
      sudo install -m 0644 "$fstab_tmp" /etc/fstab
      rm -f "$fstab_tmp"
      sudo systemctl daemon-reload
      sudo rm -rf --one-file-system -- /opt/shp/k3d /srv/shp
      ;;
  esac
}

run_self_test() {
  local self_path
  self_path="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/$(basename "${BASH_SOURCE[0]}")"

  log "self-test 1/3: argument validation"
  if "${self_path}" unknown-cmd >/dev/null 2>&1; then
    die "self-test failed: should reject unknown subcommand"
  fi
  if "${self_path}" --dry-run deploy --app invalid-svc >/dev/null 2>&1; then
    die "self-test failed: should reject invalid --app"
  fi
  if "${self_path}" --dry-run logs --namespace invalid-ns >/dev/null 2>&1; then
    die "self-test failed: should reject invalid --namespace"
  fi
  if "${self_path}" --dry-run logs --namespace apps >/dev/null 2>&1; then
    die "self-test failed: should reject legacy namespace 'apps' (use 'shp-apps')"
  fi
  local redacted
  redacted="$(printf '{"password":"s3cr3t","apiKey": "k-123","authorization":"Bearer tok","ok":"yes"}\n' | redact_logs)"
  if [[ "${redacted}" != '{"password":"[REDACTED]","apiKey":"[REDACTED]","authorization":"[REDACTED]","ok":"yes"}' ]]; then
    die "self-test failed: JSON log redaction mismatch: ${redacted}"
  fi
  if "${self_path}" --dry-run logs --tail 0 >/dev/null 2>&1; then
    die "self-test failed: should reject --tail 0"
  fi
  if "${self_path}" --dry-run cleanup --scope invalid-scope >/dev/null 2>&1; then
    die "self-test failed: should reject invalid cleanup scope"
  fi

  log "self-test 2/3: confirmation token guards"
  if "${self_path}" --dry-run cleanup --scope apps-only >/dev/null 2>&1; then
    die "self-test failed: apps-only must require confirmation token"
  fi
  if "${self_path}" --dry-run cleanup --scope apps-only --confirm WRONG >/dev/null 2>&1; then
    die "self-test failed: apps-only must reject wrong confirmation token"
  fi
  if "${self_path}" --dry-run cleanup --scope cluster-keep-data --confirm DESTROY-SHP-OCI >/dev/null 2>&1; then
    die "self-test failed: cluster-keep-data must require CLEANUP-SHP-OCI"
  fi
  if "${self_path}" --dry-run cleanup --scope cluster-purge-all --confirm CLEANUP-SHP-OCI >/dev/null 2>&1; then
    die "self-test failed: cluster-purge-all must require DESTROY-SHP-OCI"
  fi

  log "self-test 3/3: --dry-run across all subcommands"
  "${self_path}" --dry-run bootstrap >/dev/null
  "${self_path}" --dry-run deploy --app gateway >/dev/null
  "${self_path}" --dry-run status >/dev/null
  "${self_path}" --dry-run logs --namespace shp-apps --service gateway --tail 50 >/dev/null
  "${self_path}" --dry-run backup-now >/dev/null
  "${self_path}" --dry-run smoke-test >/dev/null
  "${self_path}" --dry-run start >/dev/null
  "${self_path}" --dry-run stop-apps >/dev/null
  "${self_path}" --dry-run stop-cluster --no-backup >/dev/null
  "${self_path}" --dry-run cleanup --scope docker-prune >/dev/null
  "${self_path}" --dry-run cleanup --scope apps-only --confirm CLEANUP-SHP-OCI >/dev/null
  "${self_path}" --dry-run cleanup --scope cluster-keep-data --confirm CLEANUP-SHP-OCI >/dev/null
  "${self_path}" --dry-run cleanup --scope cluster-purge-all --confirm DESTROY-SHP-OCI >/dev/null

  log "all self-tests PASSED"
}

main() {
  local subcmd=""
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --dry-run)
        SHP_DRY_RUN=1
        shift
        ;;
      --self-test)
        run_self_test
        exit 0
        ;;
      -h|--help)
        usage
        exit 0
        ;;
      -*)
        die "unknown global option: $1"
        ;;
      *)
        subcmd="$1"
        shift
        break
        ;;
    esac
  done

  [[ -n "${subcmd}" ]] || { usage; exit 1; }

  case "${subcmd}" in
    bootstrap)    cmd_bootstrap "$@" ;;
    deploy)       cmd_deploy "$@" ;;
    status)       cmd_status "$@" ;;
    logs)         cmd_logs "$@" ;;
    backup-now)   cmd_backup_now "$@" ;;
    smoke-test)   cmd_smoke_test "$@" ;;
    start)        cmd_start "$@" ;;
    stop-apps)    cmd_stop_apps "$@" ;;
    stop-cluster) cmd_stop_cluster "$@" ;;
    cleanup)      cmd_cleanup "$@" ;;
    *)            die "unknown subcommand: ${subcmd}" ;;
  esac
}

if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then
  main "$@"
fi
