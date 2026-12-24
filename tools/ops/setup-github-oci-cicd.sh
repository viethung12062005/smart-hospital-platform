#!/usr/bin/env bash
# Configure GitHub Actions Environment `oci`, Secrets, and Variables from local ~/.oci/config.
# Never prints secret values to stdout or stderr.
#
# Usage:
#   setup-github-oci-cicd.sh --instance-ocid <ocid> [options]
#   setup-github-oci-cicd.sh --handover-file <path> [options]
#   setup-github-oci-cicd.sh --self-test
set -euo pipefail

REPO="viethung12062005/smart-hospital-platform"
OCI_CONFIG="${HOME}/.oci/config"
OCI_PROFILE="DEFAULT"
INSTANCE_OCID="${OCI_INSTANCE_OCID:-}"
PUBLIC_HOST="${SHP_PUBLIC_HOST:-}"
COMPARTMENT_OCID=""
HANDOVER_FILE=""
GITOPS_APP_ID=""
GITOPS_APP_KEY=""
GITOPS_REPO_LEVEL=0
DRY_RUN=0
SELF_TEST=0

log() {
  printf '[setup-oci-cicd] %s\n' "$*"
}

die() {
  printf '[setup-oci-cicd] ERROR: %s\n' "$*" >&2
  exit 1
}

usage() {
  cat <<'EOF'
Usage:
  setup-github-oci-cicd.sh [options]
  setup-github-oci-cicd.sh --self-test

Options:
  --repo <owner/repo>        Target GitHub repository (default: viethung12062005/smart-hospital-platform)
  --oci-config <path>        Path to OCI CLI config file (default: ~/.oci/config)
  --oci-profile <name>       OCI config profile name (default: DEFAULT)
  --instance-ocid <ocid>     OCI Compute Instance OCID (or set OCI_INSTANCE_OCID / --handover-file)
  --public-host <host>       Public hostname for SHP (e.g. 161-118-219-146.sslip.io)
  --handover-file <path>     Optional handover markdown/env file to parse instance OCID & public host
  --compartment-ocid <ocid>  OCI Compartment OCID (default: tenancy from OCI config)
  --gitops-app-id <id>       Optional GitHub App ID for automated shp-gitops PRs
  --gitops-app-key <path>    Optional GitHub App private key PEM path
  --gitops-repo-level        Store GitOps App credentials at repository level for svc callers
  --dry-run                  Print Environment, Variable, and Secret NAMES only (never secret values)
  --self-test                Run offline unit tests using temporary fake config in /tmp
  -h, --help                 Show this help message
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

parse_oci_config_key() {
  local file="$1"
  local profile="$2"
  local key="$3"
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

  if [[ -z "${INSTANCE_OCID}" ]]; then
    INSTANCE_OCID="$(grep -Eo 'ocid1\.instance\.oc1\.[a-z0-9-]+\.[A-Za-z0-9]+' "${file}" | head -n 1 || true)"
  fi
  if [[ -z "${PUBLIC_HOST}" ]]; then
    PUBLIC_HOST="$(awk -F'[=: ]+' '/SHP_PUBLIC_HOST/ { for (i=1; i<=NF; i++) if ($i ~ /\./) { gsub(/["`'\'']/, "", $i); print $i; exit } }' "${file}" || true)"
    if [[ -z "${PUBLIC_HOST}" ]]; then
      PUBLIC_HOST="$(grep -Eo '[0-9]{1,3}-[0-9]{1,3}-[0-9]{1,3}-[0-9]{1,3}\.sslip\.io' "${file}" | head -n 1 || true)"
    fi
  fi
}

parse_args() {
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --repo)
        [[ $# -ge 2 ]] || die "--repo requires a value"
        REPO="$2"; shift 2 ;;
      --oci-config)
        [[ $# -ge 2 ]] || die "--oci-config requires a value"
        OCI_CONFIG="$2"; shift 2 ;;
      --oci-profile)
        [[ $# -ge 2 ]] || die "--oci-profile requires a value"
        OCI_PROFILE="$2"; shift 2 ;;
      --instance-ocid)
        [[ $# -ge 2 ]] || die "--instance-ocid requires a value"
        INSTANCE_OCID="$2"; shift 2 ;;
      --public-host)
        [[ $# -ge 2 ]] || die "--public-host requires a value"
        PUBLIC_HOST="$2"; shift 2 ;;
      --handover-file)
        [[ $# -ge 2 ]] || die "--handover-file requires a value"
        HANDOVER_FILE="$2"; shift 2 ;;
      --compartment-ocid)
        [[ $# -ge 2 ]] || die "--compartment-ocid requires a value"
        COMPARTMENT_OCID="$2"; shift 2 ;;
      --gitops-app-id)
        [[ $# -ge 2 ]] || die "--gitops-app-id requires a value"
        GITOPS_APP_ID="$2"; shift 2 ;;
      --gitops-app-key)
        [[ $# -ge 2 ]] || die "--gitops-app-key requires a value"
        GITOPS_APP_KEY="$2"; shift 2 ;;
      --gitops-repo-level)
        GITOPS_REPO_LEVEL=1; shift ;;
      --dry-run)
        DRY_RUN=1; shift ;;
      --self-test)
        SELF_TEST=1; shift ;;
      -h|--help)
        usage; exit 0 ;;
      *)
        die "unknown argument: $1" ;;
    esac
  done
}

run_self_test() {
  local self_path
  self_path="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/$(basename "${BASH_SOURCE[0]}")"

  local tmpdir
  tmpdir="$(mktemp -d)"
  # shellcheck disable=SC2064
  trap "rm -rf '${tmpdir}'" RETURN

  local fake_user="ocid1.user.oc1..fake_secret_user_token_999"
  local fake_fp="aa:bb:cc:dd:ee:ff:00:11:22:33:44:55:66:77:88:99"
  local fake_pem_marker="FAKE-SUPER-SECRET-PRIVATE-KEY-BODY-12345"
  local fake_app_marker="FAKE-GITOPS-APP-PRIVATE-KEY-BODY-67890"

  printf -- '-----BEGIN %s-----\n%s\n-----END %s-----\n' 'FAKE TEST KEY' "${fake_pem_marker}" 'FAKE TEST KEY' > "${tmpdir}/oci_api_key.pem"
  chmod 0600 "${tmpdir}/oci_api_key.pem"
  printf -- '-----BEGIN %s-----\n%s\n-----END %s-----\n' 'FAKE TEST KEY' "${fake_app_marker}" 'FAKE TEST KEY' > "${tmpdir}/gitops_app.pem"
  chmod 0600 "${tmpdir}/gitops_app.pem"

  cat > "${tmpdir}/oci_config" <<EOF
[DEFAULT]
tenancy=ocid1.tenancy.oc1..exampletenancy123
user=${fake_user}
fingerprint=${fake_fp}
region=ap-singapore-1
key_file=${tmpdir}/oci_api_key.pem
EOF

  cat > "${tmpdir}/handover.md" <<'EOF'
# OCI VM Handover
- Instance OCID: ocid1.instance.oc1.ap-singapore-1.exampleinstance123456789
- Public Host: 161-118-219-146.sslip.io
EOF

  log "self-test 1/2: dry-run with fake OCI config & handover file"
  local out
  out="$("${self_path}" \
    --repo "example/shp" \
    --oci-config "${tmpdir}/oci_config" \
    --handover-file "${tmpdir}/handover.md" \
    --gitops-app-id "123456" \
    --gitops-app-key "${tmpdir}/gitops_app.pem" \
    --dry-run 2>&1)"

  printf '%s' "${out}" | grep -q 'Environment: oci' || die "self-test failed: missing Environment: oci"
  printf '%s' "${out}" | grep -q 'OCI_TENANCY_OCID' || die "self-test failed: missing OCI_TENANCY_OCID"
  printf '%s' "${out}" | grep -q 'OCI_INSTANCE_OCID' || die "self-test failed: missing OCI_INSTANCE_OCID"
  printf '%s' "${out}" | grep -q 'SHP_PUBLIC_HOST' || die "self-test failed: missing SHP_PUBLIC_HOST"
  printf '%s' "${out}" | grep -q 'OCI_PRIVATE_KEY' || die "self-test failed: missing OCI_PRIVATE_KEY"
  printf '%s' "${out}" | grep -q 'GITOPS_APP_PRIVATE_KEY' || die "self-test failed: missing GITOPS_APP_PRIVATE_KEY"

  log "self-test 2/2: verify zero secret leakage in output"
  if printf '%s' "${out}" | grep -Fq "${fake_user}"; then
    die "self-test failed: OCI_USER_OCID leaked in output"
  fi
  if printf '%s' "${out}" | grep -Fq "${fake_fp}"; then
    die "self-test failed: OCI_FINGERPRINT leaked in output"
  fi
  if printf '%s' "${out}" | grep -Fq "${fake_pem_marker}"; then
    die "self-test failed: OCI_PRIVATE_KEY leaked in output"
  fi
  if printf '%s' "${out}" | grep -Fq "${fake_app_marker}"; then
    die "self-test failed: GITOPS_APP_PRIVATE_KEY leaked in output"
  fi

  log "all self-tests PASSED"
}

main() {
  parse_args "$@"

  if [[ "${SELF_TEST}" == "1" ]]; then
    run_self_test
    exit 0
  fi

  OCI_CONFIG="$(expand_tilde "${OCI_CONFIG}")"
  [[ -r "${OCI_CONFIG}" ]] || die "OCI config file not found or not readable: ${OCI_CONFIG}"

  if [[ -n "${HANDOVER_FILE}" ]]; then
    HANDOVER_FILE="$(expand_tilde "${HANDOVER_FILE}")"
    parse_handover_file "${HANDOVER_FILE}"
  fi

  [[ -n "${INSTANCE_OCID}" ]] || die "--instance-ocid (or OCI_INSTANCE_OCID or --handover-file) is required"

  local tenancy user_ocid fingerprint region key_file
  tenancy="$(parse_oci_config_key "${OCI_CONFIG}" "${OCI_PROFILE}" "tenancy")"
  user_ocid="$(parse_oci_config_key "${OCI_CONFIG}" "${OCI_PROFILE}" "user")"
  fingerprint="$(parse_oci_config_key "${OCI_CONFIG}" "${OCI_PROFILE}" "fingerprint")"
  region="$(parse_oci_config_key "${OCI_CONFIG}" "${OCI_PROFILE}" "region")"
  key_file="$(parse_oci_config_key "${OCI_CONFIG}" "${OCI_PROFILE}" "key_file")"

  [[ -n "${tenancy}" ]] || die "missing 'tenancy' in [${OCI_PROFILE}] of ${OCI_CONFIG}"
  [[ -n "${user_ocid}" ]] || die "missing 'user' in [${OCI_PROFILE}] of ${OCI_CONFIG}"
  [[ -n "${fingerprint}" ]] || die "missing 'fingerprint' in [${OCI_PROFILE}] of ${OCI_CONFIG}"
  [[ -n "${region}" ]] || die "missing 'region' in [${OCI_PROFILE}] of ${OCI_CONFIG}"
  [[ -n "${key_file}" ]] || die "missing 'key_file' in [${OCI_PROFILE}] of ${OCI_CONFIG}"

  key_file="$(expand_tilde "${key_file}")"
  [[ -r "${key_file}" ]] || die "OCI private key file not found or not readable: ${key_file}"

  if [[ -z "${COMPARTMENT_OCID}" ]]; then
    COMPARTMENT_OCID="${tenancy}"
  fi

  if [[ -n "${GITOPS_APP_ID}" || -n "${GITOPS_APP_KEY}" ]]; then
    [[ -n "${GITOPS_APP_ID}" && -n "${GITOPS_APP_KEY}" ]] || die "both --gitops-app-id and --gitops-app-key must be provided together"
    GITOPS_APP_KEY="$(expand_tilde "${GITOPS_APP_KEY}")"
    [[ -r "${GITOPS_APP_KEY}" ]] || die "GitOps App private key not readable: ${GITOPS_APP_KEY}"
  fi

  local gitops_scope=environment
  local scope_args=(--env oci)
  # OCI_* secrets belong only in oci. svc-* caller workflows require repository-level GitOps credentials.
  if [[ "${GITOPS_REPO_LEVEL}" == 1 ]]; then
    gitops_scope=repository
    scope_args=()
  fi
  if [[ "${DRY_RUN}" == "1" ]]; then
    cat <<EOF
[setup-oci-cicd] DRY-RUN plan for ${REPO}:
  Environment: oci
  Environment Variables (oci):
    - OCI_TENANCY_OCID     = ${tenancy}
    - OCI_COMPARTMENT_OCID = ${COMPARTMENT_OCID}
    - OCI_REGION           = ${region}
    - OCI_INSTANCE_OCID    = ${INSTANCE_OCID}
  Environment Secrets (oci, values redacted):
    - OCI_USER_OCID        = <redacted>
    - OCI_FINGERPRINT      = <redacted>
    - OCI_PRIVATE_KEY      = <from ${key_file}>
  Repository Variables:
    - SHP_PUBLIC_HOST      = ${PUBLIC_HOST:-<skipped: unset>}
EOF
    if [[ -n "${GITOPS_APP_ID}" ]]; then
      cat <<EOF
  GitOps App scope: ${gitops_scope}
    - GITOPS_APP_ID        = ${GITOPS_APP_ID}
  GitOps App Secret (values redacted):
    - GITOPS_APP_PRIVATE_KEY = <from ${GITOPS_APP_KEY}>
EOF
    fi
    exit 0
  fi

  require_cmd gh
  require_cmd jq
  gh auth status >/dev/null 2>&1 || die "gh CLI is not authenticated; run 'gh auth login' first"

  log "ensuring GitHub Environment 'oci' on ${REPO}"
  local owner_id policy reviewers
  owner_id="$(gh api "users/${REPO%%/*}" --jq .id)"
  policy='{"deployment_branch_policy":{"protected_branches":false,"custom_branch_policies":true}}'
  reviewers="$(jq --argjson id "${owner_id}" '. + {reviewers:[{type:"User",id:$id}]}' <<< "$policy")"
  if ! gh api -X PUT "repos/${REPO}/environments/oci" --input - <<< "$reviewers" >/dev/null; then
    log "WARNING: Required reviewers unavailable; check GitHub plan and permissions. Enforcing main-only policy."
    gh api -X PUT "repos/${REPO}/environments/oci" --input - <<< "$policy" >/dev/null
  fi
  local policies id
  policies="$(gh api "repos/${REPO}/environments/oci/deployment-branch-policies" --paginate --jq '.branch_policies[] | [.id,.name,.type] | @tsv')"
  local main_present=0 name type
  while IFS=$'\t' read -r id name type; do
    [[ -n "$id" ]] || continue
    if [[ "$name" == main && "$type" == branch ]]; then
      main_present=1
    else
      gh api -X DELETE "repos/${REPO}/environments/oci/deployment-branch-policies/${id}"
    fi
  done <<< "$policies"
  if [[ "$main_present" == 0 ]]; then
    gh api -X POST "repos/${REPO}/environments/oci/deployment-branch-policies" -f name=main -f type=branch >/dev/null
  fi

  log "setting Environment 'oci' Variables"
  gh variable set OCI_TENANCY_OCID --repo "${REPO}" --env oci --body "${tenancy}"
  gh variable set OCI_COMPARTMENT_OCID --repo "${REPO}" --env oci --body "${COMPARTMENT_OCID}"
  gh variable set OCI_REGION --repo "${REPO}" --env oci --body "${region}"
  gh variable set OCI_INSTANCE_OCID --repo "${REPO}" --env oci --body "${INSTANCE_OCID}"

  if [[ -n "${PUBLIC_HOST}" ]]; then
    log "setting Repository Variable SHP_PUBLIC_HOST=${PUBLIC_HOST}"
    gh variable set SHP_PUBLIC_HOST --repo "${REPO}" --body "${PUBLIC_HOST}"
  fi

  log "setting Environment 'oci' Secrets (values piped via stdin, never printed)"
  printf '%s' "${user_ocid}" | gh secret set OCI_USER_OCID --repo "${REPO}" --env oci
  printf '%s' "${fingerprint}" | gh secret set OCI_FINGERPRINT --repo "${REPO}" --env oci
  gh secret set OCI_PRIVATE_KEY --repo "${REPO}" --env oci < "${key_file}"

  if [[ -n "${GITOPS_APP_ID}" ]]; then
    log "setting ${gitops_scope} GitOps App credentials"
    gh variable set GITOPS_APP_ID --repo "${REPO}" "${scope_args[@]}" --body "${GITOPS_APP_ID}"
    gh secret set GITOPS_APP_PRIVATE_KEY --repo "${REPO}" "${scope_args[@]}" < "${GITOPS_APP_KEY}"
  fi

  cat <<EOF

[setup-oci-cicd] Configured GitHub Actions OCI CI/CD for ${REPO}:
  [x] Environment: oci
  [x] Env Variables: OCI_TENANCY_OCID, OCI_COMPARTMENT_OCID, OCI_REGION, OCI_INSTANCE_OCID
  [x] Env Secrets:   OCI_USER_OCID, OCI_FINGERPRINT, OCI_PRIVATE_KEY
  [$( [[ -n "${PUBLIC_HOST}" ]] && echo "x" || echo " " )] Repo Variable: SHP_PUBLIC_HOST
  [$( [[ -n "${GITOPS_APP_ID}" ]] && echo "x" || echo " " )] ${gitops_scope} GitOps App: GITOPS_APP_ID + GITOPS_APP_PRIVATE_KEY

Next step:
  Trigger workflow 'oci-deploy' with action=bootstrap (dry_run=true first to verify):
    gh workflow run oci-deploy.yml --repo ${REPO} -f action=bootstrap -f dry_run=true
EOF
}

if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then
  main "$@"
fi
