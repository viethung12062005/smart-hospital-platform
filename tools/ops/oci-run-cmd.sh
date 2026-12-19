#!/usr/bin/env bash
# Dispatch a shell command to an OCI VM over HTTPS via OCI Instance Agent Run Command.
# Never requires port 22 to be opened to the internet.
# Usage:
#   oci-run-cmd.sh (--command <cmd> | --script-file <path>) [options]
#   oci-run-cmd.sh --self-test
set -euo pipefail

export SUPPRESS_LABEL_WARNING=True
export OCI_CLI_SUPPRESS_FILE_PERMISSIONS_WARNING=True

MAX_PAYLOAD_BYTES=3072
POLL_INTERVAL_SECONDS=5

OCI_TENANCY_OCID="${OCI_TENANCY_OCID:-}"
OCI_COMPARTMENT_OCID="${OCI_COMPARTMENT_OCID:-}"
OCI_INSTANCE_OCID="${OCI_INSTANCE_OCID:-}"
OCI_TIMEOUT_SECONDS="${OCI_TIMEOUT_SECONDS:-900}"
OCI_DISPLAY_NAME="${OCI_DISPLAY_NAME:-}"
OCI_RUN_AS="${OCI_RUN_AS:-shpops}"
OCI_SKIP_PREFLIGHT="${OCI_SKIP_PREFLIGHT:-0}"

COMMAND_TEXT=""
SCRIPT_FILE=""
DRY_RUN=0
SELF_TEST=0

log() {
  printf '[oci-run-cmd] %s\n' "$*" >&2
}

die() {
  printf '[oci-run-cmd] ERROR: %s\n' "$*" >&2
  exit 1
}

usage() {
  cat <<'EOF'
Usage:
  oci-run-cmd.sh (--command <string> | --script-file <path>) [options]
  oci-run-cmd.sh --self-test

Options:
  --command <string>         Shell command string to execute on the OCI VM
  --script-file <path>       Path to a shell script file to execute on the OCI VM
  --timeout <seconds>        Execution timeout in seconds (default: 900)
  --display-name <name>      Run Command display name (default: shp-ops-<utc>)
  --compartment-ocid <ocid>  OCI Compartment OCID (default: OCI_COMPARTMENT_OCID or OCI_TENANCY_OCID)
  --instance-ocid <ocid>     OCI Compute Instance OCID (default: OCI_INSTANCE_OCID)
  --run-as <user>            Target Linux user on the VM (default: shpops)
  --dry-run                  Validate payload size and print summary without dispatching
  --self-test                Run offline unit tests (no OCI credentials required)
  -h, --help                 Show this help message

Environment variables:
  OCI_TENANCY_OCID           OCI Tenancy OCID (fallback for OCI_COMPARTMENT_OCID)
  OCI_COMPARTMENT_OCID       OCI Compartment OCID
  OCI_INSTANCE_OCID          OCI Compute Instance OCID
  OCI_TIMEOUT_SECONDS        Execution timeout in seconds (default: 900)
  OCI_DISPLAY_NAME           Run Command display name
  OCI_RUN_AS                 Target Linux user on the VM (default: shpops)
  OCI_SKIP_PREFLIGHT         Set to 1 to skip OCI preflight checks in --dry-run mode
EOF
}

require_cmd() {
  local bin="$1"
  command -v "${bin}" >/dev/null 2>&1 || die "required command not found: ${bin}"
}

sanitize_name() {
  local raw="$1"
  local cleaned
  cleaned="$(printf '%s' "${raw}" | tr -c 'A-Za-z0-9._-' '-')"
  cleaned="${cleaned#-}"
  if [[ -z "${cleaned}" ]]; then
    cleaned="shp-ops"
  fi
  printf '%s' "${cleaned}"
}

validate_inputs() {
  if [[ -n "${COMMAND_TEXT}" && -n "${SCRIPT_FILE}" ]]; then
    die "specify either --command or --script-file, not both"
  fi
  if [[ -z "${COMMAND_TEXT}" && -z "${SCRIPT_FILE}" ]]; then
    die "one of --command or --script-file is required"
  fi
  if [[ -n "${SCRIPT_FILE}" && ! -r "${SCRIPT_FILE}" ]]; then
    die "script file is not readable: ${SCRIPT_FILE}"
  fi
  if ! [[ "${OCI_TIMEOUT_SECONDS}" =~ ^[0-9]+$ ]] || [[ "${OCI_TIMEOUT_SECONDS}" -lt 30 ]]; then
    die "invalid timeout '${OCI_TIMEOUT_SECONDS}'; must be an integer >= 30"
  fi
  if ! [[ "${OCI_RUN_AS}" =~ ^[a-z_][a-z0-9_-]*$ ]]; then
    die "invalid --run-as user '${OCI_RUN_AS}'"
  fi
  if [[ -z "${OCI_DISPLAY_NAME}" ]]; then
    OCI_DISPLAY_NAME="shp-ops-$(date -u +%Y%m%dT%H%M%SZ)"
  fi
  if [[ -z "${OCI_COMPARTMENT_OCID}" ]]; then
    OCI_COMPARTMENT_OCID="${OCI_TENANCY_OCID}"
  fi
}

build_bootstrap_payload() {
  local raw_script="$1"
  local display_name="$2"
  local run_as="$3"

  local safe_name b64 wrapper payload_bytes
  safe_name="$(sanitize_name "${display_name}")"
  b64="$(printf '%s' "${raw_script}" | gzip -9 | base64 | tr -d '\n')"

  # shellcheck disable=SC2016
  printf -v wrapper '%s\n' \
    '#!/bin/bash' \
    'set -euo pipefail' \
    'S=$(mktemp /tmp/shp-rc.XXXXXX.sh)' \
    'E=$(mktemp /tmp/shp-rc.XXXXXX.err)' \
    'trap '\''rm -f "$S" "$E"'\'' EXIT' \
    'base64 -d <<'\''SHP_RC_EOF'\'' | gunzip >"$S"' \
    "${b64}" \
    'SHP_RC_EOF' \
    'chmod 0644 "$S"' \
    "L=\"/opt/shp/logs/${safe_name}.log\"" \
    "sudo -n -u \"${run_as}\" -H /bin/bash -c 'mkdir -p /opt/shp/logs && set -o pipefail && exec bash \"\$1\" 2>&1 | tee \"\$2\"' _ \"\$S\" \"\$L\" >/dev/null 2>\"\$E\" && RC=0 || RC=\$?" \
    'if [ -s "$L" ]; then tail -c 950 "$L"; elif [ -s "$E" ]; then tail -c 950 "$E"; fi' \
    'exit "$RC"'

  payload_bytes="$(LC_ALL=C printf '%s' "${wrapper}" | wc -c | tr -dc '0-9')"
  if [[ "${payload_bytes}" -ge "${MAX_PAYLOAD_BYTES}" ]]; then
    die "compressed bootstrap payload is ${payload_bytes} bytes, which exceeds the ${MAX_PAYLOAD_BYTES}-byte limit (reduce script size or invoke a script on the VM)"
  fi

  printf '%s' "${wrapper}"
}

run_preflight() {
  require_cmd oci
  require_cmd jq

  [[ -n "${OCI_COMPARTMENT_OCID}" ]] || die "OCI_COMPARTMENT_OCID (or OCI_TENANCY_OCID) is required"
  [[ -n "${OCI_INSTANCE_OCID}" ]] || die "OCI_INSTANCE_OCID is required"

  log "preflight 1/2: checking compute instance lifecycle state..."
  local instance_state
  instance_state="$(oci compute instance get \
    --instance-id "${OCI_INSTANCE_OCID}" \
    --query 'data."lifecycle-state"' \
    --raw-output)"
  if [[ "${instance_state}" != "RUNNING" ]]; then
    die "compute instance ${OCI_INSTANCE_OCID} is in state '${instance_state}', expected 'RUNNING'"
  fi

  log "preflight 2/2: checking Oracle Cloud Agent Run Command plugin..."
  local plugin_status
  plugin_status="$(oci instance-agent plugin get \
    --compartment-id "${OCI_COMPARTMENT_OCID}" \
    --instanceagent-id "${OCI_INSTANCE_OCID}" \
    --plugin-name "Compute Instance Run Command" \
    --query 'data.status' \
    --raw-output)"
  if [[ "${plugin_status}" != "RUNNING" ]]; then
    die "Compute Instance Run Command plugin status is '${plugin_status}', expected 'RUNNING'"
  fi

  log "preflight passed (instance=RUNNING, plugin=RUNNING)"
}

dispatch_and_poll() {
  local wrapper="$1"

  local target_json content_json cmd_id
  target_json="$(jq -cn --arg inst "${OCI_INSTANCE_OCID}" '{instanceId: $inst}')"
  content_json="$(jq -cn --arg text "${wrapper}" '{source: {sourceType: "TEXT", text: $text}, output: {outputType: "TEXT"}}')"

  log "dispatching Run Command '${OCI_DISPLAY_NAME}' (timeout=${OCI_TIMEOUT_SECONDS}s, user=${OCI_RUN_AS})..."
  cmd_id="$(oci instance-agent command create \
    --compartment-id "${OCI_COMPARTMENT_OCID}" \
    --display-name "${OCI_DISPLAY_NAME}" \
    --timeout-in-seconds "${OCI_TIMEOUT_SECONDS}" \
    --target "${target_json}" \
    --content "${content_json}" \
    --query 'data.id' \
    --raw-output)"

  [[ -n "${cmd_id}" ]] || die "failed to obtain command OCID from oci instance-agent command create"
  log "command created: ${cmd_id}"

  local exec_json state exit_code output_text
  local deadline=$((SECONDS + OCI_TIMEOUT_SECONDS + 60))
  while (( SECONDS < deadline )); do
    if exec_json="$(oci instance-agent command-execution get \
      --command-id "${cmd_id}" \
      --instance-id "${OCI_INSTANCE_OCID}" \
      --output json --connection-timeout 5 --read-timeout 10 --no-retry 2>/dev/null)"; then
    state="$(printf '%s' "${exec_json}" | jq -r '.data["lifecycle-state"] // .data.lifecycleState // "UNKNOWN"')"
    case "${state}" in
      SUCCEEDED|FAILED|TIMED_OUT|CANCELED)
        break
        ;;
      *)
        log "command state: ${state} (polling every ${POLL_INTERVAL_SECONDS}s)..."

        ;;
    esac
    else
      log "Polling failed; retrying"
    fi
    sleep "${POLL_INTERVAL_SECONDS}"
  done
  (( SECONDS < deadline )) || die "Run Command polling deadline exceeded"

  exit_code="$(printf '%s' "${exec_json}" | jq -r '.data.content["exit-code"] // .data.content.exitCode // empty')"
  output_text="$(printf '%s' "${exec_json}" | jq -r '.data.content.text // ""')"

  log "command finished: state=${state}, exit_code=${exit_code:-unknown}"
  if [[ -n "${output_text}" ]]; then
    printf '%s\n' "${output_text}"
  fi

  if [[ "${state}" == "SUCCEEDED" ]]; then
    if [[ -n "${exit_code}" && "${exit_code}" =~ ^[0-9]+$ ]]; then
      return "${exit_code}"
    fi
    return 0
  fi

  if [[ -n "${exit_code}" && "${exit_code}" =~ ^[0-9]+$ && "${exit_code}" -ne 0 ]]; then
    return "${exit_code}"
  fi
  return 1
}

run_self_test() {
  local self_path
  self_path="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/$(basename "${BASH_SOURCE[0]}")"

  log "self-test 1/4: payload compression & round-trip decode"
  local sample_script='echo "hello-from-shp-oci" && uname -m'
  local wrapper bytes decoded
  wrapper="$(build_bootstrap_payload "${sample_script}" "test-run-01" "shpops")"
  bytes="$(LC_ALL=C printf '%s' "${wrapper}" | wc -c | tr -dc '0-9')"
  if [[ "${bytes}" -ge "${MAX_PAYLOAD_BYTES}" ]]; then
    die "self-test failed: expected payload < ${MAX_PAYLOAD_BYTES} bytes, got ${bytes}"
  fi
  decoded="$(printf '%s\n' "${wrapper}" | awk '/^base64 -d <<'\''SHP_RC_EOF'\''/{flag=1;next}/^SHP_RC_EOF$/{flag=0}flag' | base64 -d | gunzip)"
  if [[ "${decoded}" != "${sample_script}" ]]; then
    die "self-test failed: round-trip decoded script mismatch"
  fi
  if ! printf '%s' "${wrapper}" | grep -q 'sudo -n -u "shpops" -H /bin/bash -c'; then
    die "self-test failed: wrapper missing expected sudo invocation"
  fi
  if ! printf '%s' "${wrapper}" | grep -q '/opt/shp/logs/test-run-01.log'; then
    die "self-test failed: wrapper missing expected log path"
  fi
  # shellcheck disable=SC2016
  if ! printf '%s' "${wrapper}" | grep -Fq 'tail -c 950 "$L"'; then
    die "self-test failed: wrapper missing expected tail -c 950 output cap"
  fi

  log "self-test 2/4: argument parsing & --dry-run"
  local dry_out
  dry_out="$(OCI_SKIP_PREFLIGHT=1 OCI_INSTANCE_OCID="ocid1.instance.oc1..example" OCI_TENANCY_OCID="ocid1.tenancy.oc1..example" \
    "${self_path}" --command "echo ok" --display-name "self-test-dry" --timeout 120 --dry-run 2>&1)"
  if ! printf '%s' "${dry_out}" | grep -q 'DRY-RUN'; then
    die "self-test failed: expected DRY-RUN summary output"
  fi

  log "self-test 3/4: reject invalid / conflicting arguments"
  if OCI_SKIP_PREFLIGHT=1 "${self_path}" --command "a" --script-file "/dev/null" --dry-run >/dev/null 2>&1; then
    die "self-test failed: should reject both --command and --script-file"
  fi
  if OCI_SKIP_PREFLIGHT=1 "${self_path}" --dry-run >/dev/null 2>&1; then
    die "self-test failed: should reject missing --command and --script-file"
  fi
  if OCI_SKIP_PREFLIGHT=1 "${self_path}" --command "echo hi" --timeout 5 --dry-run >/dev/null 2>&1; then
    die "self-test failed: should reject timeout < 30"
  fi

  log "self-test 4/4: refuse payload >= ${MAX_PAYLOAD_BYTES} bytes"
  local tmp_big
  tmp_big="$(mktemp)"
  # Generate incompressible pseudo-random ASCII > 3072 bytes so gzip+base64 exceeds limit
  head -c 3000 /dev/urandom | base64 > "${tmp_big}"
  if OCI_SKIP_PREFLIGHT=1 "${self_path}" --script-file "${tmp_big}" --dry-run >/dev/null 2>&1; then
    rm -f "${tmp_big}"
    die "self-test failed: expected refusal for oversized payload"
  fi
  rm -f "${tmp_big}"

  log "all self-tests PASSED"
}

parse_args() {
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --command)
        [[ $# -ge 2 ]] || die "--command requires a value"
        COMMAND_TEXT="$2"
        shift 2
        ;;
      --script-file)
        [[ $# -ge 2 ]] || die "--script-file requires a value"
        SCRIPT_FILE="$2"
        shift 2
        ;;
      --timeout)
        [[ $# -ge 2 ]] || die "--timeout requires a value"
        OCI_TIMEOUT_SECONDS="$2"
        shift 2
        ;;
      --display-name)
        [[ $# -ge 2 ]] || die "--display-name requires a value"
        OCI_DISPLAY_NAME="$2"
        shift 2
        ;;
      --compartment-ocid)
        [[ $# -ge 2 ]] || die "--compartment-ocid requires a value"
        OCI_COMPARTMENT_OCID="$2"
        shift 2
        ;;
      --instance-ocid)
        [[ $# -ge 2 ]] || die "--instance-ocid requires a value"
        OCI_INSTANCE_OCID="$2"
        shift 2
        ;;
      --run-as)
        [[ $# -ge 2 ]] || die "--run-as requires a value"
        OCI_RUN_AS="$2"
        shift 2
        ;;
      --dry-run)
        DRY_RUN=1
        shift
        ;;
      --self-test)
        SELF_TEST=1
        shift
        ;;
      -h|--help)
        usage
        exit 0
        ;;
      *)
        die "unknown argument: $1"
        ;;
    esac
  done
}

main() {
  parse_args "$@"

  if [[ "${SELF_TEST}" == "1" ]]; then
    run_self_test
    exit 0
  fi

  validate_inputs

  local raw_script
  if [[ -n "${SCRIPT_FILE}" ]]; then
    raw_script="$(cat "${SCRIPT_FILE}")"
  else
    raw_script="${COMMAND_TEXT}"
  fi

  local wrapper payload_bytes
  wrapper="$(build_bootstrap_payload "${raw_script}" "${OCI_DISPLAY_NAME}" "${OCI_RUN_AS}")"
  payload_bytes="$(LC_ALL=C printf '%s' "${wrapper}" | wc -c | tr -dc '0-9')"

  if [[ "${DRY_RUN}" == "1" ]]; then
    if [[ "${OCI_SKIP_PREFLIGHT}" != "1" ]]; then
      run_preflight
    fi
    cat <<EOF
[oci-run-cmd] DRY-RUN summary:
  display_name:     ${OCI_DISPLAY_NAME}
  compartment_ocid: ${OCI_COMPARTMENT_OCID:-<unset>}
  instance_ocid:    ${OCI_INSTANCE_OCID:-<unset>}
  run_as:           ${OCI_RUN_AS}
  timeout_seconds:  ${OCI_TIMEOUT_SECONDS}
  payload_bytes:    ${payload_bytes} / ${MAX_PAYLOAD_BYTES}
EOF
    exit 0
  fi

  run_preflight
  dispatch_and_poll "${wrapper}"
}

if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then
  main "$@"
fi
