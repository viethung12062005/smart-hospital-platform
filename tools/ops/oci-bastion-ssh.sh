#!/usr/bin/env bash
# Auto-create or reuse an OCI Bastion PORT_FORWARDING session and connect/exec over SSH.
# Zero hardcoded OCIDs or secrets; supports handover file discovery, -L port-forwarding,
# interactive shell, and non-interactive remote command execution.
#
# Usage:
#   oci-bastion-ssh.sh [options] [-- <remote command...>]
#   oci-bastion-ssh.sh --self-test
set -euo pipefail

export SUPPRESS_LABEL_WARNING=True
export OCI_CLI_SUPPRESS_FILE_PERMISSIONS_WARNING=True

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"

OCI_CONFIG="${OCI_CLI_CONFIG_FILE:-${HOME}/.oci/config}"
OCI_PROFILE="${OCI_CLI_PROFILE:-DEFAULT}"

HANDOVER_FILE=""
HANDOVER_EXPLICIT=0
BASTION_OCID="${OCI_BASTION_OCID:-}"
INSTANCE_OCID="${OCI_INSTANCE_OCID:-}"
TARGET_IP="${OCI_TARGET_PRIVATE_IP:-}"
REGION="${OCI_REGION:-}"
SSH_USER="${OCI_SSH_USER:-shpops}"
SSH_KEY="${OCI_SSH_KEY:-}"
SSH_PUB_KEY="${OCI_SSH_PUB_KEY:-}"
TTL=10800
MIN_REMAINING=300
SESSION_ONLY=0
DRY_RUN=0
SELF_TEST=0

LOCAL_FORWARDS=()
REMOTE_CMD=()

log() {
  printf '[bastion-ssh] %s\n' "$*" >&2
}

die() {
  printf '[bastion-ssh] ERROR: %s\n' "$*" >&2
  exit 1
}

usage() {
  cat <<'EOF'
Usage:
  oci-bastion-ssh.sh [options] [-- <remote command...>]
  oci-bastion-ssh.sh --self-test

Options:
  --handover-file <path>         Optional handover file to parse bastion/instance OCIDs and region
                                 (default: ../oci-vm-handover/OCI_VM_HANDOVER.md if present)
  --bastion-ocid <ocid>          OCI Bastion OCID (env: OCI_BASTION_OCID)
  --instance-ocid <ocid>         OCI Compute Instance OCID (env: OCI_INSTANCE_OCID)
  --target-ip <private-ip>       Target VM private IP (env: OCI_TARGET_PRIVATE_IP; auto-discovered if omitted)
  --region <region>              OCI region, e.g. ap-singapore-1 (env: OCI_REGION)
  --user <os-user>               SSH OS user on target VM (env: OCI_SSH_USER, default: shpops)
  --ssh-key <path>               SSH private key path (env: OCI_SSH_KEY; auto-detects id_ed25519 then id_rsa)
  --ssh-pub-key <path>           SSH public key path (env: OCI_SSH_PUB_KEY; default: <ssh-key>.pub)
  --ttl <seconds>                Bastion session TTL in seconds (180..10800, default: 10800)
  --min-remaining <seconds>      Minimum remaining TTL to reuse an ACTIVE session (default: 300)
  -L, --local-forward <spec>     SSH local port forward (repeatable, e.g. -L 8443:127.0.0.1:6443)
  --session-only                 Ensure an ACTIVE session exists and print OCID + SSH command without connecting
  --dry-run                      Print planned OCI/SSH actions without creating a session or connecting
  --self-test                    Run offline unit tests (zero OCI/SSH network calls)
  -h, --help                     Show this help message
  -- <remote command...>         Execute remote command non-interactively and return its exit code.
                                 A single argument (e.g. -- 'kubectl get pods -A | grep shp') is
                                 passed to the remote shell as-is; multiple arguments (e.g.
                                 -- kubectl get pods -A) are individually shell-quoted to preserve
                                 argument boundaries (spaces, quotes, semicolons).
EOF
}

require_cmd() {
  local bin="$1"
  command -v "${bin}" >/dev/null 2>&1 || die "required command not found: ${bin}"
}

expand_tilde() {
  local p="$1"
  # shellcheck disable=SC2088
  case "${p}" in
    "~/"*) printf '%s/%s' "${HOME}" "${p#\~/}" ;;
    "~")   printf '%s' "${HOME}" ;;
    *)     printf '%s' "${p}" ;;
  esac
}

sh_quote() {
  local s="$1"
  printf "'%s'" "${s//\'/\'\\\'\'}"
}

parse_oci_config_key() {
  local file="$1"
  local profile="$2"
  local key="$3"
  [[ -r "${file}" ]] || return 0
  awk -v prof="[${profile}]" -v want="${key}" '
    BEGIN { in_sec = 0 }
    /^[[:space:]]*#/ || /^[[:space:]]*$/ { next }
    /^[[:space:]]*\[.*\][[:space:]]*$/ {
      gsub(/^[[:space:]]+|[[:space:]]+$/, "", $0)
      in_sec = ($0 == prof)
      next
    }
    in_sec {
      pos = index($0, "=")
      if (pos > 0) {
        k = substr($0, 1, pos - 1)
        v = substr($0, pos + 1)
        gsub(/^[[:space:]]+|[[:space:]]+$/, "", k)
        gsub(/^[[:space:]]+|[[:space:]]+$/, "", v)
        if (k == want) {
          print v
          exit
        }
      }
    }
  ' "${file}"
}

parse_handover_file() {
  local file="$1"
  [[ -r "${file}" ]] || die "handover file not readable: ${file}"

  if [[ -z "${BASTION_OCID}" ]]; then
    BASTION_OCID="$(grep -Eo 'ocid1\.bastion\.oc1\.[a-z0-9-]+\.[A-Za-z0-9]+' "${file}" | head -n 1 || true)"
  fi
  if [[ -z "${INSTANCE_OCID}" ]]; then
    INSTANCE_OCID="$(grep -Eo 'ocid1\.instance\.oc1\.[a-z0-9-]+\.[A-Za-z0-9]+' "${file}" | head -n 1 || true)"
  fi
  if [[ -z "${REGION}" ]]; then
    local ocid_for_region="${BASTION_OCID:-${INSTANCE_OCID}}"
    if [[ "${ocid_for_region}" =~ ^ocid1\.(bastion|instance)\.oc1\.([a-z]{2}-[a-z0-9-]+-[0-9]+)\. ]]; then
      REGION="${BASH_REMATCH[2]}"
    else
      REGION="$(grep -Eo '(ap|us|eu|uk|ca|sa|me|af|il|mx)-[a-z]+-[0-9]+' "${file}" | head -n 1 || true)"
    fi
  fi
}

resolve_defaults() {
  if [[ "${HANDOVER_EXPLICIT}" -eq 1 ]]; then
    HANDOVER_FILE="$(expand_tilde "${HANDOVER_FILE}")"
    parse_handover_file "${HANDOVER_FILE}"
  else
    local candidate
    for candidate in "../oci-vm-handover/OCI_VM_HANDOVER.md" "${REPO_ROOT}/../oci-vm-handover/OCI_VM_HANDOVER.md"; do
      if [[ -r "${candidate}" ]]; then
        HANDOVER_FILE="${candidate}"
        parse_handover_file "${HANDOVER_FILE}"
        break
      fi
    done
  fi

  if [[ -z "${REGION}" ]]; then
    local cfg_path
    cfg_path="$(expand_tilde "${OCI_CONFIG}")"
    REGION="$(parse_oci_config_key "${cfg_path}" "${OCI_PROFILE}" "region")"
  fi
  if [[ -z "${REGION}" ]]; then
    local ocid_for_region="${BASTION_OCID:-${INSTANCE_OCID}}"
    if [[ "${ocid_for_region}" =~ ^ocid1\.(bastion|instance)\.oc1\.([a-z]{2}-[a-z0-9-]+-[0-9]+)\. ]]; then
      REGION="${BASH_REMATCH[2]}"
    fi
  fi

  if [[ -n "${SSH_KEY}" ]]; then
    SSH_KEY="$(expand_tilde "${SSH_KEY}")"
  else
    if [[ -r "${HOME}/.ssh/id_ed25519" ]]; then
      SSH_KEY="${HOME}/.ssh/id_ed25519"
    elif [[ -r "${HOME}/.ssh/id_rsa" ]]; then
      SSH_KEY="${HOME}/.ssh/id_rsa"
    fi
  fi

  if [[ -n "${SSH_PUB_KEY}" ]]; then
    SSH_PUB_KEY="$(expand_tilde "${SSH_PUB_KEY}")"
  elif [[ -n "${SSH_KEY}" ]]; then
    SSH_PUB_KEY="${SSH_KEY}.pub"
  fi
}

validate_local_forward() {
  local spec="$1"
  # Accepts [bind_addr:]local_port:remote_host:remote_port
  if [[ "${spec}" =~ ^([A-Za-z0-9._-]+:)?[0-9]{1,5}:[A-Za-z0-9._-]+:[0-9]{1,5}$ ]]; then
    return 0
  fi
  return 1
}

validate_inputs() {
  if [[ -z "${BASTION_OCID}" ]]; then
    die "OCI_BASTION_OCID (--bastion-ocid) is required (or provide --handover-file)"
  fi
  if ! [[ "${BASTION_OCID}" =~ ^ocid1\.bastion\.[A-Za-z0-9._-]+$ ]]; then
    die "invalid --bastion-ocid '${BASTION_OCID}'"
  fi

  if [[ -n "${INSTANCE_OCID}" ]] && ! [[ "${INSTANCE_OCID}" =~ ^ocid1\.instance\.[A-Za-z0-9._-]+$ ]]; then
    die "invalid --instance-ocid '${INSTANCE_OCID}'"
  fi

  if [[ -z "${TARGET_IP}" && -z "${INSTANCE_OCID}" ]]; then
    die "either --target-ip (OCI_TARGET_PRIVATE_IP) or --instance-ocid (OCI_INSTANCE_OCID) is required"
  fi
  if [[ -n "${TARGET_IP}" ]] && ! [[ "${TARGET_IP}" =~ ^([0-9]{1,3}\.){3}[0-9]{1,3}$ ]]; then
    die "invalid --target-ip '${TARGET_IP}'; expected IPv4 address"
  fi

  if [[ -z "${REGION}" ]]; then
    die "OCI region is required (--region, OCI_REGION, handover file, or ~/.oci/config)"
  fi
  if ! [[ "${REGION}" =~ ^[a-z]{2}-[a-z0-9-]+-[0-9]+$ ]]; then
    die "invalid --region '${REGION}'"
  fi

  if ! [[ "${SSH_USER}" =~ ^[a-z_][a-z0-9_.-]*$ ]]; then
    die "invalid --user '${SSH_USER}'"
  fi

  if ! [[ "${TTL}" =~ ^[0-9]+$ ]] || [[ "${TTL}" -lt 180 ]] || [[ "${TTL}" -gt 10800 ]]; then
    die "invalid --ttl '${TTL}'; must be an integer between 180 and 10800"
  fi

  if ! [[ "${MIN_REMAINING}" =~ ^[0-9]+$ ]]; then
    die "invalid --min-remaining '${MIN_REMAINING}'; must be a non-negative integer"
  fi

  if [[ "${#LOCAL_FORWARDS[@]}" -gt 0 ]]; then
    local fwd
    for fwd in "${LOCAL_FORWARDS[@]}"; do
      validate_local_forward "${fwd}" || die "invalid --local-forward (-L) spec '${fwd}'; expected [bind:]local_port:remote_host:remote_port"
    done
  fi

  if [[ "${DRY_RUN}" -eq 0 ]]; then
    [[ -n "${SSH_KEY}" && -r "${SSH_KEY}" ]] || die "SSH private key not found or unreadable: ${SSH_KEY:-<none>} (pass --ssh-key)"
    [[ -n "${SSH_PUB_KEY}" && -r "${SSH_PUB_KEY}" ]] || die "SSH public key not found or unreadable: ${SSH_PUB_KEY:-<none>} (pass --ssh-pub-key)"
  fi
}

# Reads `oci bastion session list` JSON on stdin and prints "<session_id>\t<remaining_seconds>"
# for the best reusable ACTIVE PORT_FORWARDING session targeting <target_ip>:22.
# If <expected_pub_key> is non-empty, only sessions matching the normalized public key
# (<key-type> <base64-blob>) are eligible for reuse.
select_reusable_session() {
  local target_ip="$1"
  local min_remaining="$2"
  local now_epoch="${3:-}"
  local expected_pub_key="${4:-}"

  python3 -c '
import datetime
import json
import sys
import time

def normalize_pub_key(raw_key):
    if not isinstance(raw_key, str):
        return ""
    parts = raw_key.strip().split()
    if len(parts) < 2:
        return ""
    return f"{parts[0]} {parts[1]}"

target_ip = sys.argv[1]
min_remaining = int(sys.argv[2])
now_epoch = float(sys.argv[3]) if len(sys.argv) > 3 and sys.argv[3] else time.time()
expected_pub_key = normalize_pub_key(sys.argv[4]) if len(sys.argv) > 4 else ""

raw = sys.stdin.read().strip()
if not raw:
    sys.exit(0)

doc = json.loads(raw)
sessions = doc.get("data", []) if isinstance(doc, dict) else doc
if not isinstance(sessions, list):
    sys.exit(0)

best_id = None
best_remaining = -1

for s in sessions:
    if not isinstance(s, dict):
        continue
    state = s.get("lifecycle-state") or s.get("lifecycleState") or ""
    if state != "ACTIVE":
        continue
    details = s.get("target-resource-details") or s.get("targetResourceDetails") or {}
    stype = (
        details.get("session-type")
        or details.get("sessionType")
        or s.get("session-type")
        or s.get("sessionType")
        or ""
    )
    if stype != "PORT_FORWARDING":
        continue
    ip = (
        details.get("target-resource-private-ip-address")
        or details.get("targetResourcePrivateIpAddress")
        or ""
    )
    port = details.get("target-resource-port")
    if port is None:
        port = details.get("targetResourcePort")
    if ip != target_ip or str(port) != "22":
        continue
    if expected_pub_key:
        key_details = s.get("key-details") or s.get("keyDetails") or {}
        sess_pub_key = (
            key_details.get("public-key-content")
            or key_details.get("publicKeyContent")
            or ""
        )
        if normalize_pub_key(sess_pub_key) != expected_pub_key:
            continue
    created_str = s.get("time-created") or s.get("timeCreated") or ""
    ttl = s.get("session-ttl-in-seconds")
    if ttl is None:
        ttl = s.get("sessionTtlInSeconds")
    if not created_str or ttl is None:
        continue
    try:
        ts = created_str.replace("Z", "+00:00")
        dt = datetime.datetime.fromisoformat(ts)
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=datetime.timezone.utc)
        remaining = int((dt.timestamp() + int(ttl)) - now_epoch)
    except Exception:
        continue
    if remaining >= min_remaining and remaining > best_remaining:
        sid = s.get("id") or ""
        if sid:
            best_id = sid
            best_remaining = remaining

if best_id is not None:
    print(f"{best_id}\t{best_remaining}")
' "${target_ip}" "${min_remaining}" "${now_epoch}" "${expected_pub_key}"
}

# Extracts bastion session OCID from either a session object or a work-request object on stdin.
extract_created_session_id() {
  python3 -c '
import json
import sys

raw = sys.stdin.read().strip()
if not raw:
    sys.exit(0)

doc = json.loads(raw)
data = doc.get("data", doc) if isinstance(doc, dict) else {}
if not isinstance(data, dict):
    sys.exit(0)

sid = data.get("id") or ""
if isinstance(sid, str) and sid.startswith("ocid1.bastionsession."):
    print(sid)
    sys.exit(0)

resources = data.get("resources") or []
if isinstance(resources, list):
    for res in resources:
        if not isinstance(res, dict):
            continue
        ident = res.get("identifier") or ""
        if isinstance(ident, str) and ident.startswith("ocid1.bastionsession."):
            print(ident)
            sys.exit(0)
'
}

build_proxy_command() {
  local ssh_key="$1"
  local session_id="$2"
  local region="$3"
  local key_for_proxy quoted_key quoted_bastion
  key_for_proxy="${ssh_key//%/%%}"
  quoted_key="$(sh_quote "${key_for_proxy}")"
  quoted_bastion="$(sh_quote "${session_id}@host.bastion.${region}.oci.oraclecloud.com")"
  printf 'ssh -i %s -o IdentitiesOnly=yes -o StrictHostKeyChecking=accept-new -o ServerAliveInterval=30 -W %%h:%%p -p 22 %s' \
    "${quoted_key}" "${quoted_bastion}"
}

build_ssh_cmd_array() {
  local ssh_key="$1"
  local session_id="$2"
  local region="$3"
  local ssh_user="$4"
  local target_ip="$5"

  local proxy_cmd
  proxy_cmd="$(build_proxy_command "${ssh_key}" "${session_id}" "${region}")"

  SSH_CMD=(
    ssh
    -i "${ssh_key}"
    -o IdentitiesOnly=yes
    -o StrictHostKeyChecking=accept-new
    -o ServerAliveInterval=30
    -o "ProxyCommand=${proxy_cmd}"
  )

  if [[ "${#LOCAL_FORWARDS[@]}" -gt 0 ]]; then
    SSH_CMD+=(-o ExitOnForwardFailure=yes)
    local fwd
    for fwd in "${LOCAL_FORWARDS[@]}"; do
      SSH_CMD+=(-L "${fwd}")
    done
  fi

  SSH_CMD+=("${ssh_user}@${target_ip}")

  if [[ "${#REMOTE_CMD[@]}" -eq 1 ]]; then
    SSH_CMD+=("${REMOTE_CMD[0]}")
  elif [[ "${#REMOTE_CMD[@]}" -gt 1 ]]; then
    local remote_arg quoted_arg
    for remote_arg in "${REMOTE_CMD[@]}"; do
      quoted_arg="'${remote_arg//\'/\'\\\'\'}'"
      SSH_CMD+=("${quoted_arg}")
    done
  fi
}

format_cmd_display() {
  local out="" arg
  for arg in "$@"; do
    if [[ -n "${out}" ]]; then
      out+=" "
    fi
    if [[ "${arg}" =~ ^[A-Za-z0-9._/:=@%-]+$ ]]; then
      out+="${arg}"
    else
      out+="$(sh_quote "${arg}")"
    fi
  done
  printf '%s' "${out}"
}

discover_target_ip() {
  log "Discovering primary private IP for instance ${INSTANCE_OCID}..."
  local ip
  ip="$(oci compute instance list-vnics \
    --instance-id "${INSTANCE_OCID}" \
    --query 'data[0]."private-ip"' \
    --raw-output)"
  [[ -n "${ip}" && "${ip}" =~ ^([0-9]{1,3}\.){3}[0-9]{1,3}$ ]] || die "failed to discover valid private IP for instance ${INSTANCE_OCID} (got '${ip}')"
  TARGET_IP="${ip}"
  log "Discovered target private IP: ${TARGET_IP}"
}

wait_for_session_active() {
  local session_id="$1"
  local max_wait=180
  local deadline=$((SECONDS + max_wait))
  local state=""

  while (( SECONDS < deadline )); do
    state="$(oci bastion session get \
      --session-id "${session_id}" \
      --query 'data."lifecycle-state"' \
      --raw-output 2>/dev/null || true)"
    case "${state}" in
      ACTIVE)
        return 0
        ;;
      FAILED|DELETED|DELETING)
        die "bastion session ${session_id} entered terminal state '${state}'"
        ;;
      *)
        log "Waiting for session ${session_id} to become ACTIVE (state=${state:-UNKNOWN})..."
        sleep 3
        ;;
    esac
  done
  die "timed out waiting for bastion session ${session_id} to become ACTIVE (last state=${state:-UNKNOWN})"
}

ensure_bastion_session() {
  local list_json match session_id remaining_sec remaining_min
  list_json="$(oci bastion session list \
    --bastion-id "${BASTION_OCID}" \
    --session-lifecycle-state ACTIVE \
    --all \
    --output json)"

  local pub_key_content=""
  if [[ -n "${SSH_PUB_KEY}" && -r "${SSH_PUB_KEY}" ]]; then
    pub_key_content="$(cat "${SSH_PUB_KEY}")"
  fi
  match="$(printf '%s' "${list_json}" | select_reusable_session "${TARGET_IP}" "${MIN_REMAINING}" "" "${pub_key_content}")"
  if [[ -n "${match}" ]]; then
    IFS=$'\t' read -r session_id remaining_sec <<< "${match}"
    remaining_min=$(( remaining_sec / 60 ))
    log "Reusing ACTIVE session ${session_id} (remaining ~${remaining_min}m)"
    printf '%s' "${session_id}"
    return 0
  fi

  log "No reusable ACTIVE session found; creating PORT_FORWARDING session (TTL=${TTL}s)..."
  local display_name create_json
  display_name="shp-ssh-$(date -u +%Y%m%d-%H%M%S)"
  create_json="$(oci bastion session create-port-forwarding \
    --bastion-id "${BASTION_OCID}" \
    --target-private-ip "${TARGET_IP}" \
    --target-port 22 \
    --ssh-public-key-file "${SSH_PUB_KEY}" \
    --session-ttl "${TTL}" \
    --display-name "${display_name}" \
    --wait-for-state SUCCEEDED \
    --max-wait-seconds 180 \
    --output json)"

  session_id="$(printf '%s' "${create_json}" | extract_created_session_id)"
  [[ -n "${session_id}" ]] || die "failed to extract bastion session OCID from create-port-forwarding output"

  wait_for_session_active "${session_id}"
  log "Created ACTIVE session ${session_id}"
  if [[ "${DRY_RUN}" -eq 0 ]]; then
    # Allow OCI Bastion's SSH proxy to finish syncing the new session's public key.
    sleep 3
  fi
  printf '%s' "${session_id}"
}

parse_args() {
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --handover-file)
        [[ $# -ge 2 ]] || die "--handover-file requires a value"
        HANDOVER_FILE="$2"
        HANDOVER_EXPLICIT=1
        shift 2
        ;;
      --bastion-ocid)
        [[ $# -ge 2 ]] || die "--bastion-ocid requires a value"
        BASTION_OCID="$2"
        shift 2
        ;;
      --instance-ocid)
        [[ $# -ge 2 ]] || die "--instance-ocid requires a value"
        INSTANCE_OCID="$2"
        shift 2
        ;;
      --target-ip)
        [[ $# -ge 2 ]] || die "--target-ip requires a value"
        TARGET_IP="$2"
        shift 2
        ;;
      --region)
        [[ $# -ge 2 ]] || die "--region requires a value"
        REGION="$2"
        shift 2
        ;;
      --user)
        [[ $# -ge 2 ]] || die "--user requires a value"
        SSH_USER="$2"
        shift 2
        ;;
      --ssh-key)
        [[ $# -ge 2 ]] || die "--ssh-key requires a value"
        SSH_KEY="$2"
        shift 2
        ;;
      --ssh-pub-key)
        [[ $# -ge 2 ]] || die "--ssh-pub-key requires a value"
        SSH_PUB_KEY="$2"
        shift 2
        ;;
      --ttl)
        [[ $# -ge 2 ]] || die "--ttl requires a value"
        TTL="$2"
        shift 2
        ;;
      --min-remaining)
        [[ $# -ge 2 ]] || die "--min-remaining requires a value"
        MIN_REMAINING="$2"
        shift 2
        ;;
      -L|--local-forward)
        [[ $# -ge 2 ]] || die "$1 requires a value"
        LOCAL_FORWARDS+=("$2")
        shift 2
        ;;
      --session-only)
        SESSION_ONLY=1
        shift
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
      --)
        shift
        REMOTE_CMD=("$@")
        break
        ;;
      *)
        die "unknown argument: $1 (use -- before remote commands, or --help)"
        ;;
    esac
  done
}

run_self_test() {
  require_cmd python3

  local self_path tmpdir
  self_path="${SCRIPT_DIR}/$(basename "${BASH_SOURCE[0]}")"
  tmpdir="$(mktemp -d)"
  # shellcheck disable=SC2064
  trap "rm -rf '${tmpdir}'" RETURN

  log "self-test 1/5: handover file parsing and override precedence"
  local handover_md="${tmpdir}/OCI_VM_HANDOVER.md"
  cat > "${handover_md}" <<'EOF'
# Sample Handover
- Bastion OCID: `ocid1.bastion.oc1.ap-singapore-1.examplebastiontest0001`
- Instance OCID: `ocid1.instance.oc1.ap-singapore-1.exampleinstancetest0001`
- Region: `ap-singapore-1`
EOF

  BASTION_OCID=""
  INSTANCE_OCID=""
  REGION=""
  parse_handover_file "${handover_md}"
  [[ "${BASTION_OCID}" == "ocid1.bastion.oc1.ap-singapore-1.examplebastiontest0001" ]] || die "self-test 1 failed: unexpected BASTION_OCID='${BASTION_OCID}'"
  [[ "${INSTANCE_OCID}" == "ocid1.instance.oc1.ap-singapore-1.exampleinstancetest0001" ]] || die "self-test 1 failed: unexpected INSTANCE_OCID='${INSTANCE_OCID}'"
  [[ "${REGION}" == "ap-singapore-1" ]] || die "self-test 1 failed: unexpected REGION='${REGION}'"

  BASTION_OCID="ocid1.bastion.oc1.us-ashburn-1.overridebastion0001"
  REGION="us-ashburn-1"
  parse_handover_file "${handover_md}"
  [[ "${BASTION_OCID}" == "ocid1.bastion.oc1.us-ashburn-1.overridebastion0001" ]] || die "self-test 1 failed: handover overwrote BASTION_OCID"
  [[ "${REGION}" == "us-ashburn-1" ]] || die "self-test 1 failed: handover overwrote REGION"

  log "self-test 2/5: ACTIVE session reuse vs expiry and target filtering"
  # Fixed reference timestamp: 2026-12-19T10:00:00Z = 1797674400
  local now_epoch=1797674400
  local sessions_json
  sessions_json="$(cat <<'EOF'
{
  "data": [
    {
      "id": "ocid1.bastionsession.oc1.ap-singapore-1.expiringsoon",
      "lifecycle-state": "ACTIVE",
      "time-created": "2026-12-19T07:02:00+00:00",
      "session-ttl-in-seconds": 10800,
      "target-resource-details": {
        "session-type": "PORT_FORWARDING",
        "target-resource-private-ip-address": "10.0.1.10",
        "target-resource-port": 22
      }
    },
    {
      "id": "ocid1.bastionsession.oc1.ap-singapore-1.wrongip",
      "lifecycle-state": "ACTIVE",
      "time-created": "2026-12-19T09:50:00Z",
      "session-ttl-in-seconds": 10800,
      "target-resource-details": {
        "session-type": "PORT_FORWARDING",
        "target-resource-private-ip-address": "10.0.1.99",
        "target-resource-port": 22
      }
    },
    {
      "id": "ocid1.bastionsession.oc1.ap-singapore-1.wrongport",
      "lifecycle-state": "ACTIVE",
      "time-created": "2026-12-19T09:50:00Z",
      "session-ttl-in-seconds": 10800,
      "target-resource-details": {
        "session-type": "PORT_FORWARDING",
        "target-resource-private-ip-address": "10.0.1.10",
        "target-resource-port": 6443
      }
    },
    {
      "id": "ocid1.bastionsession.oc1.ap-singapore-1.managedssh",
      "lifecycle-state": "ACTIVE",
      "time-created": "2026-12-19T09:50:00Z",
      "session-ttl-in-seconds": 10800,
      "target-resource-details": {
        "session-type": "MANAGED_SSH",
        "target-resource-private-ip-address": "10.0.1.10",
        "target-resource-port": 22
      }
    },
    {
      "id": "ocid1.bastionsession.oc1.ap-singapore-1.reusableolder",
      "lifecycle-state": "ACTIVE",
      "time-created": "2026-12-19T07:10:00Z",
      "session-ttl-in-seconds": 10800,
      "key-details": {
        "public-key-content": "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIMatchingKeyBlob0000000000000000000000000000 user@workstation"
      },
      "target-resource-details": {
        "session-type": "PORT_FORWARDING",
        "target-resource-private-ip-address": "10.0.1.10",
        "target-resource-port": 22
      }
    },
    {
      "id": "ocid1.bastionsession.oc1.ap-singapore-1.reusablenewer",
      "lifecycle-state": "ACTIVE",
      "time-created": "2026-12-19T09:00:00.123456+00:00",
      "session-ttl-in-seconds": 10800,
      "key-details": {
        "public-key-content": "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIMatchingKeyBlob0000000000000000000000000000 other-comment\n"
      },
      "target-resource-details": {
        "session-type": "PORT_FORWARDING",
        "target-resource-private-ip-address": "10.0.1.10",
        "target-resource-port": 22
      }
    },
    {
      "id": "ocid1.bastionsession.oc1.ap-singapore-1.differentkeynewest",
      "lifecycle-state": "ACTIVE",
      "time-created": "2026-12-19T09:55:00Z",
      "session-ttl-in-seconds": 10800,
      "key-details": {
        "public-key-content": "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIDifferentKeyBlob000000000000000000000000000 somebody@else"
      },
      "target-resource-details": {
        "session-type": "PORT_FORWARDING",
        "target-resource-private-ip-address": "10.0.1.10",
        "target-resource-port": 22
      }
    }
  ]
}
EOF
)"
  local expected_pub="ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIMatchingKeyBlob0000000000000000000000000000 local@laptop"
  local unmatched_pub="ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIUnmatchedKeyBlob000000000000000000000000000 none@laptop"
  local selected sid rem
  selected="$(printf '%s' "${sessions_json}" | select_reusable_session "10.0.1.10" "300" "${now_epoch}" "${expected_pub}")"
  IFS=$'\t' read -r sid rem <<< "${selected}"
  [[ "${sid}" == "ocid1.bastionsession.oc1.ap-singapore-1.reusablenewer" ]] || die "self-test 2 failed: expected reusablenewer (matching pubkey), got '${sid}'"
  [[ "${rem}" -eq 7200 ]] || die "self-test 2 failed: expected remaining=7200, got '${rem}'"

  # Session with a different public key must NOT be reused
  selected="$(printf '%s' "${sessions_json}" | select_reusable_session "10.0.1.10" "300" "${now_epoch}" "${unmatched_pub}")"
  [[ -z "${selected}" ]] || die "self-test 2 failed: expected no reusable session for unmatched pubkey, got '${selected}'"

  # When min-remaining exceeds all available sessions, must return empty
  selected="$(printf '%s' "${sessions_json}" | select_reusable_session "10.0.1.10" "8000" "${now_epoch}" "${expected_pub}")"
  [[ -z "${selected}" ]] || die "self-test 2 failed: expected no reusable session when min_remaining=8000, got '${selected}'"

  # Empty list must return empty
  selected="$(printf '' | select_reusable_session "10.0.1.10" "300" "${now_epoch}" "${expected_pub}")"
  [[ -z "${selected}" ]] || die "self-test 2 failed: expected empty result for empty stdin"

  log "self-test 3/5: created session OCID extraction (direct & work-request)"
  local direct_id wr_id
  direct_id="$(printf '%s' '{"data":{"id":"ocid1.bastionsession.oc1.ap-singapore-1.direct01"}}' | extract_created_session_id)"
  [[ "${direct_id}" == "ocid1.bastionsession.oc1.ap-singapore-1.direct01" ]] || die "self-test 3 failed: direct_id='${direct_id}'"
  wr_id="$(printf '%s' '{"data":{"id":"ocid1.bastionworkrequest.oc1.ap-singapore-1.wr01","resources":[{"entity-type":"Session","identifier":"ocid1.bastionsession.oc1.ap-singapore-1.fromwr01"}]}}' | extract_created_session_id)"
  [[ "${wr_id}" == "ocid1.bastionsession.oc1.ap-singapore-1.fromwr01" ]] || die "self-test 3 failed: wr_id='${wr_id}'"

  log "self-test 4/5: SSH ProxyCommand construction, % escaping, ExitOnForwardFailure, and remote cmd quoting"
  local proxy_cmd
  proxy_cmd="$(build_proxy_command "/tmp/my key/id_ed25519" "ocid1.bastionsession.oc1.ap-singapore-1.sess01" "ap-singapore-1")"
  local expected_proxy="ssh -i '/tmp/my key/id_ed25519' -o IdentitiesOnly=yes -o StrictHostKeyChecking=accept-new -o ServerAliveInterval=30 -W %h:%p -p 22 'ocid1.bastionsession.oc1.ap-singapore-1.sess01@host.bastion.ap-singapore-1.oci.oraclecloud.com'"
  [[ "${proxy_cmd}" == "${expected_proxy}" ]] || die "self-test 4 failed: unexpected ProxyCommand: ${proxy_cmd}"

  # Literal % in SSH key path must be escaped to %% while -W %h:%p stays unescaped
  local proxy_cmd_pct expected_proxy_pct
  proxy_cmd_pct="$(build_proxy_command "/tmp/100%key/id_ed25519" "ocid1.bastionsession.oc1.ap-singapore-1.sess01" "ap-singapore-1")"
  expected_proxy_pct="ssh -i '/tmp/100%%key/id_ed25519' -o IdentitiesOnly=yes -o StrictHostKeyChecking=accept-new -o ServerAliveInterval=30 -W %h:%p -p 22 'ocid1.bastionsession.oc1.ap-singapore-1.sess01@host.bastion.ap-singapore-1.oci.oraclecloud.com'"
  [[ "${proxy_cmd_pct}" == "${expected_proxy_pct}" ]] || die "self-test 4 failed: % not escaped properly in ProxyCommand: ${proxy_cmd_pct}"

  LOCAL_FORWARDS=("8443:127.0.0.1:6443" "3000:127.0.0.1:3000")
  REMOTE_CMD=("uname" "-a")
  build_ssh_cmd_array "/tmp/my key/id_ed25519" "ocid1.bastionsession.oc1.ap-singapore-1.sess01" "ap-singapore-1" "shpops" "10.0.1.10"
  [[ "${SSH_CMD[3]}" == "-o" && "${SSH_CMD[4]}" == "IdentitiesOnly=yes" ]] || die "self-test 4 failed: missing -o IdentitiesOnly=yes in SSH_CMD"
  local rendered
  rendered="$(format_cmd_display "${SSH_CMD[@]}")"
  [[ "${rendered}" == *"-o ExitOnForwardFailure=yes"* ]] || die "self-test 4 failed: missing -o ExitOnForwardFailure=yes when -L is used"
  [[ "${rendered}" == *"-L 8443:127.0.0.1:6443"* ]] || die "self-test 4 failed: missing first -L forward"
  [[ "${rendered}" == *"-L 3000:127.0.0.1:3000"* ]] || die "self-test 4 failed: missing second -L forward"
  [[ "${SSH_CMD[${#SSH_CMD[@]}-3]}" == "shpops@10.0.1.10" && "${SSH_CMD[${#SSH_CMD[@]}-2]}" == "'uname'" && "${SSH_CMD[${#SSH_CMD[@]}-1]}" == "'-a'" ]] || die "self-test 4 failed: unexpected user@ip or POSIX-quoted remote args"

  # Without -L, ExitOnForwardFailure=yes must not be added; single-arg remote cmd passed as-is
  LOCAL_FORWARDS=()
  REMOTE_CMD=("kubectl get pods -A | grep shp")
  build_ssh_cmd_array "/tmp/my key/id_ed25519" "ocid1.bastionsession.oc1.ap-singapore-1.sess01" "ap-singapore-1" "shpops" "10.0.1.10"
  rendered="$(format_cmd_display "${SSH_CMD[@]}")"
  [[ "${rendered}" != *"ExitOnForwardFailure=yes"* ]] || die "self-test 4 failed: unexpected ExitOnForwardFailure=yes without -L"
  [[ "${SSH_CMD[${#SSH_CMD[@]}-1]}" == "kubectl get pods -A | grep shp" ]] || die "self-test 4 failed: single-arg remote command was modified"

  # Multi-arg remote command must be POSIX single-quoted to preserve boundaries (spaces, quotes, semicolons, newlines)
  LOCAL_FORWARDS=()
  REMOTE_CMD=("printf" "<%s>\n" "hello world" "a;echo injected" "it's" $'line1\nline2' "\$HOME")
  build_ssh_cmd_array "/tmp/my key/id_ed25519" "ocid1.bastionsession.oc1.ap-singapore-1.sess01" "ap-singapore-1" "shpops" "10.0.1.10"
  local remote_joined="" idx
  for (( idx = 0; idx < ${#SSH_CMD[@]}; idx++ )); do
    if [[ "${SSH_CMD[${idx}]}" == "shpops@10.0.1.10" ]]; then
      remote_joined="${SSH_CMD[*]:idx+1}"
      break
    fi
  done
  local eval_out expected_eval_out
  eval_out="$(sh -c "${remote_joined}")"
  expected_eval_out="$(printf '<%s>\n' "hello world" "a;echo injected" "it's" $'line1\nline2' "\$HOME")"
  [[ "${eval_out}" == "${expected_eval_out}" ]] || die "self-test 4 failed: multi-arg POSIX quoting did not preserve boundaries (got '${eval_out}')"

  log "self-test 5/5: CLI argument validation and --dry-run offline execution"
  local clean_env=(env -u OCI_BASTION_OCID -u OCI_INSTANCE_OCID -u OCI_TARGET_PRIVATE_IP -u OCI_REGION -u OCI_SSH_USER -u OCI_SSH_KEY -u OCI_SSH_PUB_KEY)
  if "${clean_env[@]}" "${self_path}" --handover-file "${handover_md}" --ttl 10 --dry-run >/dev/null 2>&1; then
    die "self-test 5 failed: expected --ttl 10 to fail validation"
  fi
  if "${clean_env[@]}" "${self_path}" --handover-file "${handover_md}" --ttl 10801 --dry-run >/dev/null 2>&1; then
    die "self-test 5 failed: expected --ttl 10801 to fail validation"
  fi
  if "${clean_env[@]}" "${self_path}" --handover-file "${handover_md}" --min-remaining -5 --dry-run >/dev/null 2>&1; then
    die "self-test 5 failed: expected --min-remaining -5 to fail validation"
  fi
  if "${clean_env[@]}" "${self_path}" --handover-file "${handover_md}" -L "not-a-forward" --dry-run >/dev/null 2>&1; then
    die "self-test 5 failed: expected invalid -L spec to fail validation"
  fi
  if "${clean_env[@]}" "${self_path}" --bastion-ocid "invalid-ocid" --target-ip "10.0.1.10" --region "ap-singapore-1" --dry-run >/dev/null 2>&1; then
    die "self-test 5 failed: expected invalid bastion OCID to fail validation"
  fi

  local dummy_key="${tmpdir}/id_ed25519"
  : > "${dummy_key}"
  : > "${dummy_key}.pub"
  local dry_out
  dry_out="$("${clean_env[@]}" \
    "${self_path}" \
    --handover-file "${handover_md}" \
    --target-ip "10.0.1.10" \
    --ssh-key "${dummy_key}" \
    -L "8443:127.0.0.1:6443" \
    --dry-run -- uname -a)"
  printf '%s\n' "${dry_out}" | grep -q 'ocid1.bastion.oc1.ap-singapore-1.examplebastiontest0001' || die "self-test 5 failed: dry-run output missing bastion OCID"
  printf '%s\n' "${dry_out}" | grep -q 'ProxyCommand=' || die "self-test 5 failed: dry-run output missing ProxyCommand"
  printf '%s\n' "${dry_out}" | grep -Fq "shpops@10.0.1.10 ''\\''uname'\\''' ''\\''-a'\\'''" || die "self-test 5 failed: dry-run output missing POSIX-quoted remote command"

  log "all 5 self-tests passed"
}

main() {
  parse_args "$@"

  if [[ "${SELF_TEST}" -eq 1 ]]; then
    run_self_test
    exit 0
  fi

  resolve_defaults
  validate_inputs

  if [[ "${DRY_RUN}" -eq 1 ]]; then
    local preview_ip="${TARGET_IP:-<auto-discovered-private-ip>}"
    local preview_key="${SSH_KEY:-~/.ssh/id_ed25519}"
    local preview_pub="${SSH_PUB_KEY:-${preview_key}.pub}"
    build_ssh_cmd_array "${preview_key}" "<session-ocid>" "${REGION}" "${SSH_USER}" "${preview_ip}"

    printf '[bastion-ssh] DRY-RUN summary\n'
    printf '  handover_file: %s\n' "${HANDOVER_FILE:-<none>}"
    printf '  bastion_ocid:  %s\n' "${BASTION_OCID}"
    printf '  instance_ocid: %s\n' "${INSTANCE_OCID:-<none>}"
    printf '  target_ip:     %s\n' "${preview_ip}"
    printf '  region:        %s\n' "${REGION}"
    printf '  ssh_user:      %s\n' "${SSH_USER}"
    printf '  ssh_key:       %s\n' "${preview_key}"
    printf '  ssh_pub_key:   %s\n' "${preview_pub}"
    printf '  ttl_seconds:   %s\n' "${TTL}"
    printf '  min_remaining: %s\n' "${MIN_REMAINING}"
    printf '  session_only:  %s\n' "${SESSION_ONLY}"
    if [[ -z "${TARGET_IP}" ]]; then
      printf '  plan[1]:       oci compute instance list-vnics --instance-id %s\n' "${INSTANCE_OCID}"
    fi
    printf '  plan[session]: reuse ACTIVE PORT_FORWARDING session (>= %ss remaining) or create (TTL=%ss)\n' "${MIN_REMAINING}" "${TTL}"
    printf '  plan[ssh]:     %s\n' "$(format_cmd_display "${SSH_CMD[@]}")"
    exit 0
  fi

  require_cmd oci
  require_cmd python3
  require_cmd ssh

  if [[ -z "${TARGET_IP}" ]]; then
    discover_target_ip
  fi

  local session_id
  session_id="$(ensure_bastion_session)"

  build_ssh_cmd_array "${SSH_KEY}" "${session_id}" "${REGION}" "${SSH_USER}" "${TARGET_IP}"

  if [[ "${SESSION_ONLY}" -eq 1 ]]; then
    printf 'SESSION_OCID=%s\n' "${session_id}"
    printf 'SSH_COMMAND=%s\n' "$(format_cmd_display "${SSH_CMD[@]}")"
    exit 0
  fi

  exec "${SSH_CMD[@]}"
}

main "$@"
