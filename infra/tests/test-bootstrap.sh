#!/usr/bin/env bash
# Offline tests for infra/bootstrap. Every external tool is a stub that records its calls.
# Run: infra/tests/test-bootstrap.sh
set -uo pipefail

TESTS="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BOOT="$(cd "${TESTS}/../bootstrap" && pwd)"
WORK="$(mktemp -d)"
trap 'rm -rf "${WORK}"' EXIT
PASS=0
FAIL=0

ok() { PASS=$((PASS + 1)); printf 'ok   %s\n' "$1"; }
bad() { FAIL=$((FAIL + 1)); printf 'FAIL %s\n' "$1"; }
check() { # name, command...
  local name="$1"
  shift
  if "$@"; then ok "${name}"; else bad "${name}"; fi
}

new_env() { # fresh sandbox: stubs, call log, state
  ENVDIR="$(mktemp -d "${WORK}/env.XXXX")"
  mkdir -p "${ENVDIR}/bin" "${ENVDIR}/shp"
  CALLS="${ENVDIR}/calls.log"
  : >"${CALLS}"
  export CALLS ENVDIR
  # k3d: keeps "cluster exists" in a state file
  cat >"${ENVDIR}/bin/k3d" <<'EOF'
#!/usr/bin/env bash
echo "k3d $*" >>"${CALLS}"
case "$1 $2" in
  "cluster list") [[ -f "${ENVDIR}/cluster" ]] && echo "shp 1/1 0/0 true" ; exit 0 ;;
  "cluster create") touch "${ENVDIR}/cluster" ;;
  "cluster delete") rm -f "${ENVDIR}/cluster" ;;
esac
exit 0
EOF
  cat >"${ENVDIR}/bin/docker" <<'EOF'
#!/usr/bin/env bash
echo "docker $*" >>"${CALLS}"
if [[ "$*" == "ps --format {{.Names}}" && -n "${DOCKER_RUNNING:-}" ]]; then
  printf '%s\n' "${DOCKER_RUNNING}"
fi
exit 0
EOF
  cat >"${ENVDIR}/bin/systemctl" <<'EOF'
#!/usr/bin/env bash
echo "systemctl $*" >>"${CALLS}"
exit 0
EOF
  cat >"${ENVDIR}/bin/kubectl" <<'EOF'
#!/usr/bin/env bash
echo "kubectl $*" >>"${CALLS}"
case "$*" in
  *"get nodes"*) echo "k3d-shp-server-0 Ready control-plane 1m v1" ;;
  *"get namespace argocd"*) [[ -f "${ENVDIR}/ns-argocd" ]] || exit 1 ;;
  *"create namespace argocd"*) touch "${ENVDIR}/ns-argocd" ;;
  *"rollout status deployment/argocd-server"*) [[ "${ARGOCD_NOT_READY:-0}" == "1" ]] && exit 1 ;;
  *"get service -A"*) [[ "${LB_443:-0}" == "1" ]] && printf '80\n443\n' ;;
  *"get crd gateways.gateway.networking.k8s.io"*) [[ "${GATEWAY_CRD:-0}" == "1" ]] || exit 1 ;;
  *"get gateways.gateway.networking.k8s.io -A"*) [[ "${GATEWAY_HTTPS_READY:-0}" == "1" ]] && printf 'True\n' ;;
  *"apply -f "*) printf '%s\n' "$*" >>"${ENVDIR}/applied" ;;
  *"get cronjob "*)
    for c in ${CRONJOBS:-}; do [[ " $* " == *" get cronjob ${c} "* ]] && exit 0; done
    exit 1
    ;;
  *"get statefulset"* | *"get crd"*) exit 1 ;;
esac
exit 0
EOF
  cat >"${ENVDIR}/bin/helm" <<'EOF'
#!/usr/bin/env bash
echo "helm $*" >>"${CALLS}"
exit 0
EOF
  cat >"${ENVDIR}/bin/git" <<'EOF'
#!/usr/bin/env bash
echo "git $*" >>"${CALLS}"
if [[ "${1:-}" == "clone" ]]; then
  dest="${!#}"
  mkdir -p "${dest}/bootstrap"
  if [[ "${GIT_CLONE_EMPTY:-0}" != "1" ]]; then
    printf '# stub values\n' >"${dest}/bootstrap/argocd-values-oci.yaml"
    printf '# stub root app\n' >"${dest}/bootstrap/root-oci.yaml"
  fi
fi
exit 0
EOF
  cat >"${ENVDIR}/bin/ss" <<'EOF'
#!/usr/bin/env bash
for a in "$@"; do
  for p in ${SS_BUSY:-}; do
    [[ "$a" == "sport = :${p}" ]] && echo "LISTEN 0 4096 0.0.0.0:${p} 0.0.0.0:* users:((\"other\",pid=1,fd=3))"
  done
done
exit 0
EOF
  cat >"${ENVDIR}/bin/curl" <<'EOF'
#!/usr/bin/env bash
echo "curl $*" >>"${CALLS}"
[[ "${CURL_FAIL:-0}" == "1" ]] && exit 7
exit 0
EOF
  printf '#!/usr/bin/env bash\necho aarch64\n' >"${ENVDIR}/bin/uname"
  chmod +x "${ENVDIR}"/bin/*
  export PATH="${ENVDIR}/bin:${ORIG_PATH}"
  export SHP_ROOT="${ENVDIR}/shp" SHP_SKIP_DOCKER=1 SHP_SKIP_TOOLS=1 SHP_SKIP_ARGOCD=1 MIN_FREE_GB=1
  export DOCKER_DAEMON_JSON="${ENVDIR}/daemon.json" SS_BUSY=""
  unset SHP_PLAN SHP_GITOPS_DIR SHP_REQUIRE_HTTPS_PROBE CURL_FAIL ARGOCD_NOT_READY LB_443 GATEWAY_CRD GATEWAY_HTTPS_READY
}
ORIG_PATH="${PATH}"

calls_have() { grep -q -- "$1" "${CALLS}"; }
calls_lack() { ! grep -q -- "$1" "${CALLS}"; }

# --- install: plan mode changes nothing
new_env
"${BOOT}/install-k3d.sh" --plan >"${ENVDIR}/out" 2>&1
check "install --plan exits 0" test $? -eq 0
check "install --plan does not create the cluster" calls_lack "cluster create"
check "install --plan creates no directory" test ! -d "${SHP_ROOT}/k3s-server"

# --- install: first run creates, second run changes nothing
new_env
"${BOOT}/install-k3d.sh" >"${ENVDIR}/out" 2>&1
check "install first run exits 0" test $? -eq 0
check "install creates the cluster from the config" calls_have "cluster create --config ${BOOT}/k3d-shp.yaml"
check "install creates data directories 0700" test "$(stat -c %a "${SHP_ROOT}/k3s-server")" = "700"
check "install self_test kubectl uses only context k3d-shp" bash -c "! grep '^kubectl ' '${CALLS}' | grep -v -- '--context k3d-shp '"
: >"${CALLS}"
"${BOOT}/install-k3d.sh" >"${ENVDIR}/out" 2>&1
check "install second run exits 0" test $? -eq 0
check "install second run does not create again" calls_lack "cluster create"
check "daemon.json written with live-restore" grep -q live-restore "${DOCKER_DAEMON_JSON}"

# --- install: never clobbers an existing daemon.json and respects running containers
new_env
printf '%s' '{"custom": true}' >"${DOCKER_DAEMON_JSON}"
SHP_SKIP_DOCKER=0 "${BOOT}/install-k3d.sh" >"${ENVDIR}/out" 2>&1
check "install with existing daemon.json exits 0" test $? -eq 0
check "existing daemon.json is not overwritten" test "$(cat "${DOCKER_DAEMON_JSON}")" = '{"custom": true}'
check "existing daemon.json logs warning" grep -q "WARNING:.*already exists" "${ENVDIR}/out"
check "existing daemon.json does not restart docker" calls_lack "systemctl restart docker"

new_env
SHP_SKIP_DOCKER=0 DOCKER_RUNNING="other-app" "${BOOT}/install-k3d.sh" >"${ENVDIR}/out" 2>&1
check "install with other containers running exits 0" test $? -eq 0
check "other containers running skips docker restart" calls_lack "systemctl restart docker"
check "other containers running logs warning" grep -q "WARNING: other containers are running" "${ENVDIR}/out"

new_env
SHP_SKIP_DOCKER=0 DOCKER_RUNNING="other-app" "${BOOT}/install-k3d.sh" --allow-docker-restart >"${ENVDIR}/out" 2>&1
check "install with --allow-docker-restart exits 0" test $? -eq 0
check "opt-in flag allows docker restart" calls_have "systemctl restart docker"

# --- install: refuses when port 80 is held by something else, kills nothing
new_env
SS_BUSY="80" "${BOOT}/install-k3d.sh" >"${ENVDIR}/out" 2>&1
check "install refuses a busy port 80" test $? -ne 0
check "busy port message names the holder" grep -q 'users:' "${ENVDIR}/out"
check "busy port: nothing created" calls_lack "cluster create"

# --- install: refuses a cluster with a different configuration
new_env
touch "${ENVDIR}/cluster"
echo "deadbeef" >"${SHP_ROOT}/.config.sha256"
"${BOOT}/install-k3d.sh" >"${ENVDIR}/out" 2>&1
check "install refuses a changed configuration" test $? -ne 0

# --- argocd: --plan logs git/helm/kubectl steps and mutates nothing
new_env
SHP_SKIP_ARGOCD=0 "${BOOT}/install-k3d.sh" --plan >"${ENVDIR}/out" 2>&1
check "argocd --plan exits 0" test $? -eq 0
check "argocd --plan logs git clone" grep -q "git clone" "${ENVDIR}/out"
check "argocd --plan logs helm upgrade --install" grep -q "helm upgrade --install argocd argo-cd" "${ENVDIR}/out"
check "argocd --plan logs kubectl apply" grep -q "kc apply -f .*bootstrap/root-oci.yaml" "${ENVDIR}/out"
check "argocd --plan runs no git" calls_lack "^git "
check "argocd --plan runs no helm" calls_lack "^helm "
check "argocd --plan runs no kubectl" calls_lack "^kubectl "

# --- argocd: local SHP_GITOPS_DIR (first run + idempotent second run)
new_env
GITOPS="${ENVDIR}/gitops"
mkdir -p "${GITOPS}/bootstrap"
printf '# values\n' >"${GITOPS}/bootstrap/argocd-values-oci.yaml"
printf '# root\n' >"${GITOPS}/bootstrap/root-oci.yaml"
SHP_SKIP_ARGOCD=0 SHP_GITOPS_DIR="${GITOPS}" "${BOOT}/install-k3d.sh" >"${ENVDIR}/out" 2>&1
check "argocd local first run exits 0" test $? -eq 0
check "argocd local does not call git" calls_lack "^git "
check "argocd local creates argocd namespace" calls_have "^kubectl --context k3d-shp create namespace argocd$"
check "argocd local runs helm upgrade --install with context k3d-shp and values" calls_have "^helm upgrade --install argocd argo-cd --kube-context k3d-shp .* -f ${GITOPS}/bootstrap/argocd-values-oci.yaml "
check "argocd local applies root-oci.yaml with context k3d-shp" calls_have "^kubectl --context k3d-shp apply -f ${GITOPS}/bootstrap/root-oci.yaml$"
check "argocd local checks argocd-server rollout status" calls_have "^kubectl --context k3d-shp -n argocd rollout status deployment/argocd-server "
check "argocd local tracks apply -f" grep -q "bootstrap/root-oci.yaml" "${ENVDIR}/applied"
check "argocd local kubectl uses only context k3d-shp" bash -c "! grep '^kubectl ' '${CALLS}' | grep -v -- '--context k3d-shp '"
: >"${CALLS}"
SHP_SKIP_ARGOCD=0 SHP_GITOPS_DIR="${GITOPS}" "${BOOT}/install-k3d.sh" >"${ENVDIR}/out" 2>&1
check "argocd local second run exits 0" test $? -eq 0
check "argocd local second run skips create namespace" calls_lack "create namespace argocd"
check "argocd local second run still runs helm upgrade --install" calls_have "^helm upgrade --install argocd argo-cd --kube-context k3d-shp "
check "argocd local second run still applies root-oci.yaml" calls_have "^kubectl --context k3d-shp apply -f ${GITOPS}/bootstrap/root-oci.yaml$"

# --- argocd: default git clone path when SHP_SKIP_ARGOCD and SHP_GITOPS_DIR are unset
new_env
unset SHP_SKIP_ARGOCD
"${BOOT}/install-k3d.sh" >"${ENVDIR}/out" 2>&1
check "argocd git clone exits 0" test $? -eq 0
check "argocd git clone fetches shp-gitops" calls_have "^git clone --depth 1 --branch main https://github.com/viethung12062005/shp-gitops.git "
check "argocd git clone runs helm with cloned values" calls_have "^helm upgrade --install argocd argo-cd --kube-context k3d-shp .* -f .*/shp-gitops/bootstrap/argocd-values-oci.yaml "
check "argocd git clone applies cloned root-oci.yaml" calls_have "^kubectl --context k3d-shp apply -f .*/shp-gitops/bootstrap/root-oci.yaml$"
cloned_dir="$(awk '$1=="git" && $2=="clone" {print $NF}' "${CALLS}")"
check "argocd git clone cleans up temp dir" test -n "${cloned_dir}" -a ! -d "${cloned_dir}"

# --- argocd: missing gitops files fail cleanly
new_env
GITOPS="${ENVDIR}/gitops-missing-values"
mkdir -p "${GITOPS}/bootstrap"
printf '# root\n' >"${GITOPS}/bootstrap/root-oci.yaml"
SHP_SKIP_ARGOCD=0 SHP_GITOPS_DIR="${GITOPS}" "${BOOT}/install-k3d.sh" >"${ENVDIR}/out" 2>&1
check "argocd missing values exits non-zero" test $? -ne 0
check "argocd missing values reports missing file" grep -q "missing .*bootstrap/argocd-values-oci.yaml" "${ENVDIR}/out"
check "argocd missing values runs no helm" calls_lack "^helm "
check "argocd missing values runs no apply" calls_lack "apply -f"

new_env
GITOPS="${ENVDIR}/gitops-missing-root"
mkdir -p "${GITOPS}/bootstrap"
printf '# values\n' >"${GITOPS}/bootstrap/argocd-values-oci.yaml"
SHP_SKIP_ARGOCD=0 SHP_GITOPS_DIR="${GITOPS}" "${BOOT}/install-k3d.sh" >"${ENVDIR}/out" 2>&1
check "argocd missing root-oci exits non-zero" test $? -ne 0
check "argocd missing root-oci reports missing file" grep -q "missing .*bootstrap/root-oci.yaml" "${ENVDIR}/out"
check "argocd missing root-oci runs no helm" calls_lack "^helm "
check "argocd missing root-oci runs no apply" calls_lack "apply -f"

# --- self_test: initial bootstrap does not hard-fail HTTPS probe before 443 listener / TLS exists
new_env
CURL_FAIL=1 SHP_SKIP_ARGOCD=0 "${BOOT}/install-k3d.sh" >"${ENVDIR}/out" 2>&1
check "self_test skips HTTPS probe when no 443 listener exists" test $? -eq 0
check "self_test does not invoke curl https://127.0.0.1 before 443 listener" calls_lack "curl .*https://127.0.0.1"
check "self_test logs HTTPS skip notice" grep -q "NOTICE: skipping https://127.0.0.1 probe" "${ENVDIR}/out"

new_env
CURL_FAIL=1 LB_443=1 GATEWAY_CRD=1 GATEWAY_HTTPS_READY=0 "${BOOT}/install-k3d.sh" >"${ENVDIR}/out" 2>&1
check "self_test skips HTTPS probe while Gateway https listener is unprogrammed" test $? -eq 0
check "self_test logs notice while TLS cert is pending" grep -q "NOTICE: skipping https://127.0.0.1 probe" "${ENVDIR}/out"

new_env
LB_443=1 GATEWAY_CRD=1 GATEWAY_HTTPS_READY=1 "${BOOT}/install-k3d.sh" >"${ENVDIR}/out" 2>&1
check "self_test probes https://127.0.0.1 once Gateway https listener is Programmed" test $? -eq 0
check "self_test invoked curl https://127.0.0.1 when listener active" calls_have "curl -ksS -o /dev/null https://127.0.0.1"

new_env
CURL_FAIL=1 LB_443=1 "${BOOT}/install-k3d.sh" >"${ENVDIR}/out" 2>&1
check "self_test fails when active 443 listener does not answer" test $? -ne 0
check "self_test reports https://127.0.0.1 failure" grep -q "https://127.0.0.1 does not answer" "${ENVDIR}/out"

new_env
CURL_FAIL=1 SHP_REQUIRE_HTTPS_PROBE=1 "${BOOT}/install-k3d.sh" >"${ENVDIR}/out" 2>&1
check "self_test fails when SHP_REQUIRE_HTTPS_PROBE=1 and 443 fails" test $? -ne 0

new_env
ARGOCD_NOT_READY=1 SHP_SKIP_ARGOCD=0 "${BOOT}/install-k3d.sh" >"${ENVDIR}/out" 2>&1
check "self_test fails when argocd-server is not Ready" test $? -ne 0
check "self_test reports argocd-server failure" grep -q "Argo CD server deployment is not Ready" "${ENVDIR}/out"

# --- uninstall: deletes only cluster shp; data kept unless purge
new_env
touch "${ENVDIR}/cluster"
docker() { :; }
"${BOOT}/uninstall-k3d.sh" >"${ENVDIR}/out" 2>&1
check "uninstall exits 0" test $? -eq 0
check "uninstall deletes cluster shp" calls_have "cluster delete shp"
check "uninstall keeps data" test -d "${SHP_ROOT}"
check "uninstall never prunes" calls_lack "prune"
check "uninstall makes no docker call" calls_lack "^docker "
mkdir -p "${SHP_ROOT}/storage"
"${BOOT}/uninstall-k3d.sh" --purge-data >"${ENVDIR}/out" 2>&1
check "uninstall --purge-data removes SHP_ROOT" test ! -d "${SHP_ROOT}"
SHP_ROOT=/home "${BOOT}/uninstall-k3d.sh" --purge-data >"${ENVDIR}/out" 2>&1
check "uninstall refuses to purge a foreign path" test $? -ne 0

# --- shp-down / shp-up: only k3d cluster shp and context k3d-shp
new_env
touch "${ENVDIR}/cluster"
"${BOOT}/shp-down.sh" --no-backup >"${ENVDIR}/out" 2>&1
rc=$?
check "shp-down exits 0" test "${rc}" -eq 0
[[ "${rc}" -eq 0 ]] || sed 's/^/  | /' "${ENVDIR}/out"
check "shp-down stops cluster shp" calls_have "cluster stop shp"
check "shp-down never prunes or stops containers" calls_lack "docker stop"
check "shp-down kubectl uses only context k3d-shp" bash -c "! grep '^kubectl ' '${CALLS}' | grep -v -- '--context k3d-shp '"
# --- shp-down: one job per backup CronJob that exists, with the real shp-backups names
new_env
touch "${ENVDIR}/cluster"
CRONJOBS="backup-postgres-scheduling backup-postgres-keycloak backup-mongodb" "${BOOT}/shp-down.sh" >"${ENVDIR}/out" 2>&1
check "shp-down with backups exits 0" test $? -eq 0
for cj in backup-postgres-scheduling backup-postgres-keycloak backup-mongodb; do
  check "shp-down runs ${cj}" calls_have "-n data create job ${cj}-down-.*--from=cronjob/${cj}"
done
check "shp-down skips a disabled CronJob" calls_lack "create job backup-rabbitmq"

new_env
"${BOOT}/shp-down.sh" >"${ENVDIR}/out" 2>&1
check "shp-down refuses without a cluster" test $? -ne 0

new_env
touch "${ENVDIR}/cluster"
"${BOOT}/shp-up.sh" >"${ENVDIR}/out" 2>&1
rc=$?
check "shp-up exits 0" test "${rc}" -eq 0
[[ "${rc}" -eq 0 ]] || sed 's/^/  | /' "${ENVDIR}/out"
check "shp-up starts cluster shp" calls_have "cluster start shp"
new_env
SS_BUSY="443" "${BOOT}/shp-up.sh" >"${ENVDIR}/out" 2>&1
check "shp-up refuses when another process holds 443" test $? -ne 0
check "shp-up with busy port starts nothing" calls_lack "cluster start"

# --- k3d-shp.yaml: load balancer connection and file-descriptor limits (k3d v5.8.3)
check "k3d-shp.yaml sets serverlb workerConnections and nofile ulimits" python3 - "${BOOT}/k3d-shp.yaml" <<'PY'
import sys
import yaml

with open(sys.argv[1], encoding="utf-8") as fh:
    cfg = yaml.safe_load(fh)

opts = cfg["options"]
overrides = opts["k3d"]["loadbalancer"]["configOverrides"]
workers = [o for o in overrides if o.lower().startswith("settings.workerconnections=")]
assert workers == ["settings.workerConnections=16384"], f"expected exactly one workerConnections override: {overrides!r}"

ulimits = opts["runtime"]["ulimits"]
nofile = [u for u in ulimits if u.get("name") == "nofile"]
assert nofile == [{"name": "nofile", "soft": 65536, "hard": 524288}], f"unexpected nofile ulimit: {nofile!r}"
PY

# --- canary: a foreign container is never named in any call
new_env
touch "${ENVDIR}/cluster"
"${BOOT}/shp-down.sh" --no-backup >/dev/null 2>&1
"${BOOT}/shp-up.sh" >/dev/null 2>&1
"${BOOT}/uninstall-k3d.sh" >/dev/null 2>&1
check "no script call mentions learnguard" calls_lack "learnguard"

printf '\n%d passed, %d failed\n' "${PASS}" "${FAIL}"
[[ "${FAIL}" -eq 0 ]]
