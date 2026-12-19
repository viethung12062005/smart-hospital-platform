#!/usr/bin/env bash
# arm64 runtime smoke test of one of our own images (CIT-16, ADR-0026): the image is linux/arm64, does not run as
# root, and boots without an exec format error or a missing shared library. ml images also score with LightGBM.
# Needs no database, bus or secret: a Java service that stops later because a dependency is absent still passes.
set -euo pipefail

usage() {
  cat <<'USAGE'
Usage: tools/ci/arm64-smoke.sh [--dry-run] <kind> <image>
       tools/ci/arm64-smoke.sh --self-test | --help

  kind        java | ai | ml | ml-train | web | keycloak | mlflow
  image       local tag or registry reference of the image to test
  --dry-run   print the checks without calling Docker
  --self-test test the pass/fail rules of this script without Docker

Environment: SMOKE_TIMEOUT (seconds to wait for startup, default 120); SMOKE_RESULTS (file that gets one Markdown
table row per run).
USAGE
}

# Signs that the binary or one of its native libraries cannot run on this machine.
fatal_pattern='exec format error|error while loading shared libraries|cannot open shared object file|UnsatisfiedLinkError|Illegal instruction|Segmentation fault'
timeout_s=${SMOKE_TIMEOUT:-120}
container=""
kind=""
image=""

lightgbm_score='
import numpy as np, lightgbm as lgb
x = np.random.default_rng(42).random((200, 4))
y = (x[:, 0] > 0.5).astype(int)
booster = lgb.train({"objective": "binary", "verbose": -1, "num_threads": 1}, lgb.Dataset(x, y), 5)
score = booster.predict(x[:1])
assert score.shape == (1,) and 0.0 <= score[0] <= 1.0
print(f"lightgbm {lgb.__version__} scored {score[0]:.4f}")
'

is_nonroot() {
  local user=${1%%:*}
  [[ -n $user && $user != root && ! $user =~ ^0+$ ]]
}

has_fatal() { grep -Eiq "$fatal_pattern" <<<"$1"; }

record() { # result detail
  echo "$1: $kind $image ($2)"
  if [[ -n ${SMOKE_RESULTS:-} ]]; then
    printf '| %s | %s | %s | %s |\n' "$kind" "$image" "$1" "$2" >>"$SMOKE_RESULTS"
  fi
}

fail() {
  [[ -z $container ]] || docker logs "$container" 2>&1 | tail -n 60 >&2
  record FAIL "$1"
  exit 1
}

cleanup() { [[ -z $container ]] || docker rm -f "$container" >/dev/null 2>&1 || true; }

start() {
  container="arm64-smoke-$kind-$$"
  docker run -d --platform linux/arm64 --name "$container" "$@" "$image" >/dev/null || fail "container did not start"
}

running() { [[ $(docker inspect -f '{{.State.Running}}' "$container") == true ]]; }

wait_for() { # command that succeeds once the container is up
  local deadline=$((SECONDS + timeout_s))
  until "$@" >/dev/null 2>&1; do
    running || fail "container exited during startup"
    ((SECONDS < deadline)) || fail "no answer within ${timeout_s}s"
    sleep 2
  done
}

py_get() { # port and path, requested from inside a Python image
  docker exec "$container" python -c \
    "import urllib.request; urllib.request.urlopen('http://127.0.0.1:$1', timeout=4)"
}

check_health() { # port and path [extra docker run args...]
  local target=$1
  shift
  start "$@"
  wait_for py_get "$target"
}

check_lightgbm() {
  docker run --rm --platform linux/arm64 --entrypoint python "$image" -c "$lightgbm_score" ||
    fail "LightGBM did not score"
}

check_java() {
  local logs deadline=$((SECONDS + timeout_s))
  start
  # Without its database the service may exit; reaching the Spring startup line proves the JVM and the jar run.
  while true; do
    logs=$(docker logs "$container" 2>&1)
    grep -Eq 'Starting [A-Za-z]*Application' <<<"$logs" && break
    running || fail "JVM exited before the application started"
    ((SECONDS < deadline)) || fail "application did not start within ${timeout_s}s"
    sleep 2
  done
  sleep 10 # let native libraries (Netty, compression, crypto) load
}

runtime_check() {
  case $kind in
    java) check_java ;;
    ai) check_health 8080/health/live -e SHP_ENV=dev ;;
    ml)
      check_lightgbm
      check_health 8080/health/live
      ;;
    ml-train)
      check_lightgbm
      docker run --rm --platform linux/arm64 "$image" shp_ml.pipeline --help >/dev/null || fail "pipeline --help"
      ;;
    web)
      start
      wait_for docker exec "$container" wget -q -O /dev/null http://127.0.0.1:8080/
      ;;
    keycloak)
      docker run --rm --platform linux/arm64 --entrypoint /opt/keycloak/bin/kc.sh "$image" --version ||
        fail "kc.sh --version"
      ;;
    mlflow) check_health 5000/health ;;
  esac
}

describe() {
  case $kind in
    java) echo "wait for the Spring startup line" ;;
    ai) echo "GET :8080/health/live" ;;
    ml) echo "LightGBM train and score; GET :8080/health/live" ;;
    ml-train) echo "LightGBM train and score; shp_ml.pipeline --help" ;;
    web) echo "GET :8080/" ;;
    keycloak) echo "kc.sh --version" ;;
    mlflow) echo "GET :5000/health" ;;
  esac
}

self_test() {
  local failures=0 user
  for user in 10001 101 1000:0 nonroot app; do
    is_nonroot "$user" || { echo "expected non-root: $user" >&2; failures=1; }
  done
  for user in "" root 0 0:0 root:root; do
    if is_nonroot "$user"; then echo "expected root: '$user'" >&2; failures=1; fi
  done
  has_fatal 'exec /usr/bin/java: exec format error' || { echo "missed exec format error" >&2; failures=1; }
  has_fatal 'OSError: libgomp.so.1: cannot open shared object file' || { echo "missed libgomp" >&2; failures=1; }
  if has_fatal 'Connection refused: postgres:5432'; then echo "false positive" >&2; failures=1; fi
  ((failures == 0)) || return 1
  echo "self-test passed"
}

main() {
  local dry_run=0 arch user logs
  case ${1:-} in
    -h | --help) usage; return 0 ;;
    --self-test) self_test; return ;;
    --dry-run) dry_run=1; shift ;;
  esac
  if (($# != 2)); then usage >&2; return 2; fi
  kind=$1
  image=$2
  case $kind in
    java | ai | ml | ml-train | web | keycloak | mlflow) ;;
    *) echo "unknown kind: $kind" >&2; return 2 ;;
  esac
  if ((dry_run)); then
    echo "dry-run: $kind $image: architecture linux/arm64; non-root user; $(describe)"
    return 0
  fi
  trap cleanup EXIT
  arch=$(docker image inspect -f '{{.Os}}/{{.Architecture}}' "$image") || fail "image not found"
  [[ $arch == linux/arm64 ]] || fail "architecture is $arch, not linux/arm64"
  user=$(docker image inspect -f '{{.Config.User}}' "$image")
  is_nonroot "$user" || fail "runs as root (user '$user')"
  runtime_check
  if [[ -n $container ]]; then
    logs=$(docker logs "$container" 2>&1)
    if has_fatal "$logs"; then fail "native load error in the log"; fi
  fi
  record PASS "$arch, user $user, $(describe)"
}

main "$@"
