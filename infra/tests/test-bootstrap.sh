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
  *"get cronjob"* | *"get statefulset"* | *"get crd"*) exit 1 ;;
esac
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
  printf '#!/usr/bin/env bash\necho aarch64\n' >"${ENVDIR}/bin/uname"
  printf '#!/usr/bin/env bash\nexit 0\n' >"${ENVDIR}/bin/curl"
  chmod +x "${ENVDIR}"/bin/*
  export PATH="${ENVDIR}/bin:${ORIG_PATH}"
  export SHP_ROOT="${ENVDIR}/shp" SHP_SKIP_DOCKER=1 SHP_SKIP_TOOLS=1 MIN_FREE_GB=1
  export DOCKER_DAEMON_JSON="${ENVDIR}/daemon.json" SS_BUSY=""
  unset SHP_PLAN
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

# --- canary: a foreign container is never named in any call
new_env
touch "${ENVDIR}/cluster"
"${BOOT}/shp-down.sh" --no-backup >/dev/null 2>&1
"${BOOT}/shp-up.sh" >/dev/null 2>&1
"${BOOT}/uninstall-k3d.sh" >/dev/null 2>&1
check "no script call mentions learnguard" calls_lack "learnguard"

printf '\n%d passed, %d failed\n' "${PASS}" "${FAIL}"
[[ "${FAIL}" -eq 0 ]]
