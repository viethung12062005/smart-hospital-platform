#!/usr/bin/env bash
# Install Docker, k3d, kubectl, helm, create the SHP k3d cluster, and bootstrap Argo CD on Ubuntu arm64.
# Idempotent: a second run changes nothing. Stops on the first failure.
# Usage: install-k3d.sh [--plan]     (--plan prints the steps, changes nothing)
# docs/04-devops/oci-k3d-runtime.md section 2.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=lib.sh
# shellcheck source=lib.sh disable=SC1091
source "${HERE}/lib.sh"

K3D_VERSION="${K3D_VERSION:-v5.8.3}"
KUBECTL_VERSION="${KUBECTL_VERSION:-v1.31.4}"
HELM_VERSION="${HELM_VERSION:-v3.16.4}"
ARGOCD_CHART_VERSION="${ARGOCD_CHART_VERSION:-10.11.5}"
ARGOCD_CHART_REPO="${ARGOCD_CHART_REPO:-https://argoproj.github.io/argo-helm}"
ARGO_NS="${SHP_ARGO_NS:-argocd}"
SHP_GITOPS_DIR="${SHP_GITOPS_DIR:-}"
SHP_GITOPS_REPO="${SHP_GITOPS_REPO:-https://github.com/viethung12062005/shp-gitops.git}"
SHP_GITOPS_REF="${SHP_GITOPS_REF:-main}"
SHP_SKIP_ARGOCD="${SHP_SKIP_ARGOCD:-0}"
DOCKER_MAJOR="${DOCKER_MAJOR:-27}"
MIN_FREE_GB="${MIN_FREE_GB:-20}"
CONFIG_FILE="${CONFIG_FILE:-${HERE}/k3d-shp.yaml}"
BIN_DIR="${BIN_DIR:-/usr/local/bin}"

SHP_CTX="${SHP_KUBE_CONTEXT:-${SHP_PREFIX}}"
kc() { kubectl --context "${SHP_CTX}" "$@"; }

SHP_ALLOW_DOCKER_RESTART="${SHP_ALLOW_DOCKER_RESTART:-0}"
for arg in "$@"; do
  case "${arg}" in
    --plan) SHP_PLAN=1 ;;
    --allow-docker-restart) SHP_ALLOW_DOCKER_RESTART=1 ;;
    *) die "unknown argument ${arg}" ;;
  esac
done
export SHP_PLAN="${SHP_PLAN:-0}"
export SHP_ALLOW_DOCKER_RESTART

config_hash() { sha256sum "${CONFIG_FILE}" | awk '{print $1}'; }

check_preconditions() {
  log "step 1: preconditions"
  local arch
  arch="$(uname -m)"
  [[ "${arch}" == "aarch64" || "${arch}" == "arm64" ]] || die "architecture is ${arch}, need arm64"
  local free_gb
  free_gb="$(df -BG --output=avail "${SHP_DISK_PATH:-/}" | tail -n 1 | tr -dc '0-9')"
  [[ "${free_gb:-0}" -ge "${MIN_FREE_GB}" ]] || die "free disk ${free_gb} GB, need ${MIN_FREE_GB} GB"
  require_ports_free
  if command -v k3d >/dev/null 2>&1 && cluster_exists; then
    local stored="${SHP_ROOT}/.config.sha256"
    if [[ -f "${stored}" && "$(cat "${stored}")" != "$(config_hash)" ]]; then
      die "cluster ${SHP_CLUSTER} exists with a different configuration; follow the upgrade procedure (section 7)"
    fi
  fi
}

install_docker() {
  log "step 2: Docker"
  if [[ "${SHP_SKIP_DOCKER:-0}" != "1" ]] && ! command -v docker >/dev/null 2>&1; then
    run install -m 0755 -d /etc/apt/keyrings
    run curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
    run sh -c 'echo "deb [arch=arm64 signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/ubuntu $(. /etc/os-release && echo "$VERSION_CODENAME") stable" > /etc/apt/sources.list.d/docker.list'
    run apt-get update
    run sh -c "apt-get install -y \"docker-ce=5:${DOCKER_MAJOR}.*\" \"docker-ce-cli=5:${DOCKER_MAJOR}.*\" containerd.io"
  fi
  local daemon="${DOCKER_DAEMON_JSON:-/etc/docker/daemon.json}"
  local want='{"live-restore": true, "log-driver": "json-file", "log-opts": {"max-size": "20m", "max-file": "3"}}'
  if [[ -f "${daemon}" ]]; then
    if [[ "$(cat "${daemon}")" != "${want}" ]]; then
      log "WARNING: ${daemon} already exists; not overwriting (add live-restore and json-file log-opts manually if needed)"
    fi
  else
    if [[ "${SHP_PLAN}" == "1" ]]; then
      log "+ write ${daemon} (live-restore, json-file 20m x3)"
    else
      mkdir -p "$(dirname "${daemon}")"
      printf '%s' "${want}" >"${daemon}"
      if [[ "${SHP_SKIP_DOCKER:-0}" != "1" ]]; then
        if docker ps --format '{{.Names}}' 2>/dev/null | grep -vq "^${SHP_PREFIX}-"; then
          if [[ "${SHP_ALLOW_DOCKER_RESTART}" == "1" ]]; then
            systemctl restart docker
          else
            log "WARNING: other containers are running; skipping 'systemctl restart docker' (re-run with --allow-docker-restart or SHP_ALLOW_DOCKER_RESTART=1 to apply ${daemon})"
          fi
        else
          systemctl restart docker
        fi
      fi
    fi
  fi
  [[ "${SHP_SKIP_DOCKER:-0}" == "1" ]] || run systemctl enable --now docker
}

# Download URL to file, verify sha256 given as "hash" and install.
fetch_verified() {
  local url="$1" expect="$2" dest="$3" tmp
  tmp="$(mktemp)"
  curl -fsSL "${url}" -o "${tmp}"
  if [[ "$(sha256sum "${tmp}" | awk '{print $1}')" != "${expect}" ]]; then
    rm -f "${tmp}"
    die "checksum mismatch for ${url}"
  fi
  install -m 0755 "${tmp}" "${dest}"
  rm -f "${tmp}"
}

install_tools() {
  log "step 3: k3d ${K3D_VERSION}, kubectl ${KUBECTL_VERSION}, helm ${HELM_VERSION}"
  [[ "${SHP_SKIP_TOOLS:-0}" == "1" ]] && return 0
  local base="https://github.com/k3d-io/k3d/releases/download/${K3D_VERSION}"
  if ! k3d version 2>/dev/null | grep -q "k3d version ${K3D_VERSION}"; then
    if [[ "${SHP_PLAN}" == "1" ]]; then
      log "+ install k3d ${K3D_VERSION} with checksum"
    else
      local sum
      sum="$(curl -fsSL "${base}/checksums.txt" | awk '/_dist\/k3d-linux-arm64$/ {print $1}')"
      [[ -n "${sum}" ]] || die "no checksum for k3d-linux-arm64"
      fetch_verified "${base}/k3d-linux-arm64" "${sum}" "${BIN_DIR}/k3d"
    fi
  fi
  if ! kubectl version --client 2>/dev/null | grep -q "${KUBECTL_VERSION}"; then
    if [[ "${SHP_PLAN}" == "1" ]]; then
      log "+ install kubectl ${KUBECTL_VERSION} with checksum"
    else
      local url="https://dl.k8s.io/release/${KUBECTL_VERSION}/bin/linux/arm64/kubectl"
      fetch_verified "${url}" "$(curl -fsSL "${url}.sha256")" "${BIN_DIR}/kubectl"
    fi
  fi
  if ! helm version --short 2>/dev/null | grep -q "${HELM_VERSION}"; then
    if [[ "${SHP_PLAN}" == "1" ]]; then
      log "+ install helm ${HELM_VERSION} with checksum"
    else
      local tgz="helm-${HELM_VERSION}-linux-arm64.tar.gz" work
      work="$(mktemp -d)"
      curl -fsSL "https://get.helm.sh/${tgz}" -o "${work}/${tgz}"
      local want
      want="$(curl -fsSL "https://get.helm.sh/${tgz}.sha256sum" | awk '{print $1}')"
      [[ "$(sha256sum "${work}/${tgz}" | awk '{print $1}')" == "${want}" ]] || die "checksum mismatch for helm"
      tar -xzf "${work}/${tgz}" -C "${work}"
      install -m 0755 "${work}/linux-arm64/helm" "${BIN_DIR}/helm"
      rm -rf "${work}"
    fi
  fi
}

make_dirs() {
  log "step 4: ${SHP_ROOT} directories"
  local d
  for d in k3s-server containerd storage backup; do
    run install -d -m 0700 "${SHP_ROOT}/${d}"
  done
}

create_cluster() {
  log "step 5: cluster ${SHP_CLUSTER}"
  if cluster_exists; then
    log "cluster ${SHP_CLUSTER} already exists with the same configuration; nothing to do"
    return 0
  fi
  run k3d cluster create --config "${CONFIG_FILE}"
  if [[ "${SHP_PLAN}" != "1" ]]; then
    config_hash >"${SHP_ROOT}/.config.sha256"
  fi
}

ARGOCD_TMP_DIR=""
cleanup_argocd_tmp() {
  if [[ -n "${ARGOCD_TMP_DIR}" ]]; then
    rm -rf "${ARGOCD_TMP_DIR}"
  fi
}

argocd_step() {
  log "step 6: Argo CD ${ARGOCD_CHART_VERSION} and OCI root app-of-apps"
  if [[ "${SHP_SKIP_ARGOCD}" == "1" ]]; then
    log "Argo CD bootstrap skipped (SHP_SKIP_ARGOCD=1)"
    return 0
  fi

  local gitops_dir="${SHP_GITOPS_DIR}"
  if [[ -z "${gitops_dir}" ]]; then
    if [[ "${SHP_PLAN}" == "1" ]]; then
      gitops_dir="<shp-gitops>"
      run git clone --depth 1 --branch "${SHP_GITOPS_REF}" "${SHP_GITOPS_REPO}" "${gitops_dir}"
    else
      ARGOCD_TMP_DIR="$(mktemp -d)"
      trap cleanup_argocd_tmp EXIT
      gitops_dir="${ARGOCD_TMP_DIR}/shp-gitops"
      run git clone --depth 1 --branch "${SHP_GITOPS_REF}" "${SHP_GITOPS_REPO}" "${gitops_dir}"
    fi
  fi

  local argocd_values="${gitops_dir}/bootstrap/argocd-values-oci.yaml"
  local root_app="${gitops_dir}/bootstrap/root-oci.yaml"
  if [[ "${SHP_PLAN}" != "1" ]]; then
    [[ -f "${argocd_values}" ]] || die "missing ${argocd_values}"
    [[ -f "${root_app}" ]] || die "missing ${root_app}"
  fi

  if [[ "${SHP_PLAN}" == "1" ]] || ! kc get namespace "${ARGO_NS}" >/dev/null 2>&1; then
    run kc create namespace "${ARGO_NS}"
  fi

  run helm upgrade --install argocd argo-cd \
    --kube-context "${SHP_CTX}" \
    --repo "${ARGOCD_CHART_REPO}" \
    --version "${ARGOCD_CHART_VERSION}" \
    --namespace "${ARGO_NS}" \
    --create-namespace \
    -f "${argocd_values}" \
    --wait \
    --timeout 5m

  run kc apply -f "${root_app}"

  cleanup_argocd_tmp
  ARGOCD_TMP_DIR=""
}

https_listener_active() {
  # True when an in-cluster LoadBalancer Service exposes 443 and (when Gateway API is installed) an https listener is Programmed.
  local lb_ports gw_ready
  lb_ports="$(kc get service -A -o jsonpath='{range .items[?(@.spec.type=="LoadBalancer")]}{range .spec.ports[*]}{.port}{"\n"}{end}{end}' 2>/dev/null || true)"
  grep -qx '443' <<<"${lb_ports}" || return 1
  if kc get crd gateways.gateway.networking.k8s.io >/dev/null 2>&1; then
    gw_ready="$(kc get gateways.gateway.networking.k8s.io -A -o jsonpath='{range .items[*]}{range .status.listeners[?(@.name=="https")]}{range .conditions[?(@.type=="Programmed")]}{.status}{"\n"}{end}{end}{end}' 2>/dev/null || true)"
    grep -qx 'True' <<<"${gw_ready}" || return 1
  fi
  return 0
}

self_test() {
  log "step 7: self-test"
  [[ "${SHP_PLAN}" == "1" ]] && return 0
  cluster_exists || die "cluster ${SHP_CLUSTER} is not present"
  kc get nodes --no-headers | awk '{print $2}' | grep -qx Ready || die "node is not Ready"
  if [[ "${SHP_SKIP_ARGOCD}" != "1" ]]; then
    kc -n "${ARGO_NS}" rollout status deployment/argocd-server --timeout=180s >/dev/null \
      || die "Argo CD server deployment is not Ready"
  else
    log "Argo CD server readiness check skipped (SHP_SKIP_ARGOCD=1)"
  fi
  if [[ "${SHP_REQUIRE_HTTPS_PROBE:-0}" == "1" ]] || https_listener_active; then
    curl -ksS -o /dev/null https://127.0.0.1 || die "https://127.0.0.1 does not answer"
  else
    log "NOTICE: skipping https://127.0.0.1 probe (no active 443 listener yet; provision gateway.hostname / TLS or set SHP_REQUIRE_HTTPS_PROBE=1)"
  fi
  local published
  published="$(docker ps --filter "name=^${SHP_PREFIX}-" --format '{{.Ports}}' | tr ',' '\n' | grep -o '[0-9.]*:[0-9]*->' | sort -u | tr -d '\n' || true)"
  log "published: ${published}"
  if [[ "${SHP_REQUIRE_METADATA_BLOCK:-0}" == "1" ]]; then
    if kc run shp-selftest --rm -i --restart=Never --image=curlimages/curl --command -- \
      curl -s -m 3 http://169.254.169.254/ >/dev/null 2>&1; then
      die "pod can reach 169.254.169.254 (ADR-0025)"
    fi
  else
    log "metadata block check skipped (set SHP_REQUIRE_METADATA_BLOCK=1 once GOP-16 policies exist)"
  fi
}

main() {
  check_preconditions
  install_docker
  install_tools
  make_dirs
  create_cluster
  argocd_step
  self_test
  log "done"
}

if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then
  main "$@"
fi
