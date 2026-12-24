#!/usr/bin/env bash
# Idempotently generate and upload all 48 OCI Vault secrets referenced by
# shp-gitops/envs/oci/secrets.yaml (CIT-19, ADR-0025).
#
# Secret values are NEVER printed to stdout/stderr and NEVER passed on the
# command line (ps argv); OCI write payloads are streamed via stdin into
# umask-077 temp JSON files (file://...) removed immediately and on EXIT trap.
#
# Usage:
#   bootstrap-oci-vault-secrets.sh --vault-ocid <ocid> [options]
#   bootstrap-oci-vault-secrets.sh --self-test
set -euo pipefail

OCI_CONFIG="${OCI_CLI_CONFIG_FILE:-${HOME}/.oci/config}"
OCI_PROFILE="${OCI_CLI_PROFILE:-DEFAULT}"
VAULT_OCID="${OCI_VAULT_OCID:-}"
KEY_OCID="${OCI_VAULT_KEY_OCID:-}"
COMPARTMENT_OCID="${OCI_COMPARTMENT_OCID:-}"
AGE_KEY_OUT="${HOME}/.config/shp/backup-age.key"
ALLOW_PLACEHOLDER_EXTERNAL=0
ALLOW_EMPTY_GEMINI=0
ROTATE=0
DRY_RUN=0
SELF_TEST=0

WORK_TMPDIR=""

# Exact 48 OCI Vault secret names from shp-gitops/envs/oci/secrets.yaml.
readonly VAULT_ITEM_NAMES=(
  # Databases & stores (14)
  "keycloak-db-password"
  "scheduling-db-password"
  "mongodb-root-password"
  "mongodb-keyfile"
  "opensearch-username"
  "opensearch-password"
  "redis-password"
  "rabbitmq-default-user"
  "rabbitmq-default-pass"
  "azurite-audit-account"
  "azurite-audit-key"
  "azurite-audit-connection-string"
  "smtp-relay-username"
  "smtp-relay-password"
  # Identity & OIDC clients (13)
  "keycloak-admin-password"
  "keycloak-smtp-password"
  "keycloak-audit-rabbitmq-url"
  "keycloak-client-secret-shp-api"
  "keycloak-client-secret-svc-gateway"
  "keycloak-client-secret-svc-scheduling"
  "keycloak-client-secret-svc-clinical"
  "keycloak-client-secret-svc-document"
  "keycloak-client-secret-svc-notification"
  "keycloak-client-secret-svc-audit"
  "keycloak-client-secret-svc-ai"
  "keycloak-client-secret-svc-ml"
  "keycloak-client-secret-svc-keycloak"
  # Application services (14)
  "clinical-mongodb-uri"
  "audit-mongodb-uri"
  "document-mongodb-uri"
  "notification-mongodb-uri"
  "ai-mongodb-uri"
  "ml-mongodb-uri"
  "ai-rabbitmq-url"
  "ml-rabbitmq-url"
  "national-id-enc-key"
  "national-id-hash-key"
  "s3-access-key"
  "s3-secret-key"
  "deepseek-api-key"
  "gemini-api-key"
  # Backups, immutable audit & observability (7)
  "backup-age-public-key"
  "backup-s3-access-key"
  "backup-s3-secret-key"
  "audit-s3-access-key"
  "audit-s3-secret-key"
  "grafana-admin-user"
  "grafana-admin-password"
)

declare -A VAULT_ITEM_VALUES=()
declare -A EXISTING_VAULT_ITEMS=()
PLACEHOLDER_WARNINGS=()

# Map each derived secret to its parent password/key secret.
# Creating a derived secret with a freshly generated password while its parent
# already exists in Vault (and is skipped because --rotate is not set) would
# desync connection URIs/passwords from the running backing service.
readonly -A DERIVED_SECRET_PARENTS=(
  ["clinical-mongodb-uri"]="mongodb-root-password"
  ["audit-mongodb-uri"]="mongodb-root-password"
  ["document-mongodb-uri"]="mongodb-root-password"
  ["notification-mongodb-uri"]="mongodb-root-password"
  ["ai-mongodb-uri"]="mongodb-root-password"
  ["ml-mongodb-uri"]="mongodb-root-password"
  ["keycloak-audit-rabbitmq-url"]="rabbitmq-default-pass"
  ["ai-rabbitmq-url"]="rabbitmq-default-pass"
  ["ml-rabbitmq-url"]="rabbitmq-default-pass"
  ["azurite-audit-connection-string"]="azurite-audit-key"
  ["keycloak-smtp-password"]="smtp-relay-password"
)

log() {
  printf '[vault-bootstrap] %s\n' "$*"
}

warn() {
  printf '[vault-bootstrap] WARN: %s\n' "$*" >&2
}

die() {
  printf '[vault-bootstrap] ERROR: %s\n' "$*" >&2
  exit 1
}

cleanup() {
  if [[ -n "${WORK_TMPDIR}" && -d "${WORK_TMPDIR}" ]]; then
    find "${WORK_TMPDIR}" -depth -delete 2>/dev/null || true
  fi
}

trap cleanup EXIT INT TERM

usage() {
  cat <<'EOF'
Usage:
  bootstrap-oci-vault-secrets.sh --vault-ocid <ocid> [options]
  bootstrap-oci-vault-secrets.sh --self-test

Options:
  --vault-ocid <ocid>            OCI Vault OCID (env: OCI_VAULT_OCID)
  --key-ocid <ocid>              OCI Vault master key OCID (env: OCI_VAULT_KEY_OCID;
                                 auto-discovered from vault if omitted)
  --compartment-ocid <ocid>      OCI Compartment OCID (env: OCI_COMPARTMENT_OCID;
                                 defaults to tenancy in ~/.oci/config)
  --oci-config <path>            OCI CLI config path (default: ~/.oci/config)
  --oci-profile <name>           OCI CLI profile name (default: DEFAULT)
  --age-key-out <path>           Path to save generated age private key with 0600 mode
                                 (default: ~/.config/shp/backup-age.key; never overwritten)
  --allow-placeholder-external   Allow placeholder values for external SMTP/S3/LLM secrets
                                 during initial bring-up (warns which secrets need real values)
  --allow-empty-gemini           Allow placeholder gemini-api-key when DEEPSEEK_API_KEY is set
  --rotate                       Update existing ACTIVE Vault secrets via update-base64
                                 (default: false; existing secrets are skipped)
  --dry-run                      Print the 48 secret names and CREATE/SKIP/UPDATE plan
                                 without calling OCI write APIs or printing secret values
  --self-test                    Run offline verification tests (zero OCI network calls)
  -h, --help                     Show this help message

External secret environment variables:
  SMTP_RELAY_USERNAME, SMTP_RELAY_PASSWORD
  S3_ACCESS_KEY, S3_SECRET_KEY
  BACKUP_S3_ACCESS_KEY, BACKUP_S3_SECRET_KEY   (default to S3_ACCESS_KEY / S3_SECRET_KEY)
  AUDIT_S3_ACCESS_KEY, AUDIT_S3_SECRET_KEY     (default to S3_ACCESS_KEY / S3_SECRET_KEY)
  DEEPSEEK_API_KEY, GEMINI_API_KEY
  BACKUP_AGE_PUBLIC_KEY                        (optional if age-keygen or --age-key-out exists)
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

ensure_work_tmpdir() {
  if [[ -z "${WORK_TMPDIR}" ]]; then
    umask 077
    WORK_TMPDIR="$(mktemp -d "${TMPDIR:-/tmp}/shp-vault-bootstrap.XXXXXX")"
    chmod 700 "${WORK_TMPDIR}"
  fi
}

rand_alnum() {
  local len="$1"
  local out="" chunk=""
  while (( ${#out} < len )); do
    chunk="$(openssl rand -base64 "$((len * 2))" | tr -dc 'A-Za-z0-9')"
    out+="${chunk}"
  done
  printf '%s' "${out:0:len}"
}

rand_hex() {
  local bytes="$1"
  openssl rand -hex "${bytes}"
}

rand_base64_nowrap() {
  local bytes="$1"
  openssl rand -base64 "${bytes}" | tr -d '\n\r '
}

rand_char_from() {
  local charset="$1"
  local n="${#charset}"
  local hex idx
  hex="$(openssl rand -hex 2)"
  idx=$(( 16#${hex} % n ))
  printf '%s' "${charset:idx:1}"
}

rand_opensearch_password() {
  # 32 chars guaranteed to include uppercase, lowercase, digit, and symbol,
  # while excluding URI-reserved (@:/?#%) and shell-quoting characters.
  local p1 p2 p3 p4 c_up c_lo c_di c_sy
  p1="$(rand_alnum 7)"
  p2="$(rand_alnum 7)"
  p3="$(rand_alnum 7)"
  p4="$(rand_alnum 7)"
  c_up="$(rand_char_from "ABCDEFGHIJKLMNOPQRSTUVWXYZ")"
  c_lo="$(rand_char_from "abcdefghijklmnopqrstuvwxyz")"
  c_di="$(rand_char_from "0123456789")"
  c_sy="$(rand_char_from "!%^*+=-_")"
  printf '%s%s%s%s%s%s%s%s' "${p1}" "${c_up}" "${p2}" "${c_lo}" "${p3}" "${c_di}" "${p4}" "${c_sy}"
}

extract_age_public_key_from_file() {
  local key_file="$1"
  local pub=""
  if command -v age-keygen >/dev/null 2>&1; then
    pub="$(age-keygen -y "${key_file}" 2>/dev/null || true)"
  fi
  if [[ -z "${pub}" ]]; then
    pub="$(awk '/^# public key: age1[0-9a-z]+$/ { print $4; exit }' "${key_file}")"
  fi
  [[ "${pub}" =~ ^age1[0-9a-z]+$ ]] || die "failed to extract valid age public key from existing file: ${key_file}"
  printf '%s' "${pub}"
}

resolve_backup_age_public_key() {
  if [[ -n "${BACKUP_AGE_PUBLIC_KEY:-}" ]]; then
    [[ "${BACKUP_AGE_PUBLIC_KEY}" =~ ^age1[0-9a-z]+$ ]] || die "BACKUP_AGE_PUBLIC_KEY must start with 'age1'"
    printf '%s' "${BACKUP_AGE_PUBLIC_KEY}"
    return 0
  fi

  local out_path
  out_path="$(expand_tilde "${AGE_KEY_OUT}")"

  if [[ -f "${out_path}" ]]; then
    extract_age_public_key_from_file "${out_path}"
    return 0
  fi

  if command -v age-keygen >/dev/null 2>&1; then
    if [[ "${DRY_RUN}" -eq 1 ]]; then
      log "[dry-run] would generate age keypair at ${out_path} (mode 0600)" >&2
      printf '%s' "age1dryrunplaceholder000000000000000000000000000000000000000000"
      return 0
    fi
    local parent_dir
    parent_dir="$(dirname "${out_path}")"
    umask 077
    mkdir -p "${parent_dir}"
    # Double-check non-existence to guarantee we never overwrite an existing key file.
    [[ ! -e "${out_path}" ]] || die "refusing to overwrite existing age key file: ${out_path}"
    age-keygen -o "${out_path}" >/dev/null 2>&1
    chmod 600 "${out_path}"
    log "generated backup age private key at ${out_path} (mode 0600)" >&2
    extract_age_public_key_from_file "${out_path}"
    return 0
  fi

  die "age-keygen is not installed and BACKUP_AGE_PUBLIC_KEY is not set; install 'age' (e.g. apt install age) or export BACKUP_AGE_PUBLIC_KEY=age1..."
}

build_all_secrets() {
  VAULT_ITEM_VALUES=()
  PLACEHOLDER_WARNINGS=()

  local missing_external=()

  # --- Databases & stores (14) ---
  local kc_db_pass sched_db_pass mongo_pass mongo_keyfile
  local os_user os_pass redis_pass rb_user rb_pass
  local az_acct az_key az_conn
  local smtp_user smtp_pass

  kc_db_pass="$(rand_alnum 32)"
  sched_db_pass="$(rand_alnum 32)"
  mongo_pass="$(rand_alnum 32)"
  mongo_keyfile="$(rand_base64_nowrap 756)"
  os_user="${OPENSEARCH_USERNAME:-admin}"
  os_pass="$(rand_opensearch_password)"
  redis_pass="$(rand_alnum 32)"
  rb_user="${RABBITMQ_DEFAULT_USER:-shp}"
  rb_pass="$(rand_alnum 32)"
  az_acct="${AZURITE_AUDIT_ACCOUNT:-shpaudit}"
  az_key="$(rand_base64_nowrap 64)"
  az_conn="DefaultEndpointsProtocol=http;AccountName=${az_acct};AccountKey=${az_key};BlobEndpoint=http://azurite.data.svc.cluster.local:10000/${az_acct};"

  if [[ -n "${SMTP_RELAY_USERNAME:-}" ]]; then
    smtp_user="${SMTP_RELAY_USERNAME}"
  elif [[ "${ALLOW_PLACEHOLDER_EXTERNAL}" -eq 1 ]]; then
    smtp_user="placeholder-smtp-user"
    PLACEHOLDER_WARNINGS+=("smtp-relay-username")
  else
    missing_external+=("SMTP_RELAY_USERNAME")
    smtp_user=""
  fi

  if [[ -n "${SMTP_RELAY_PASSWORD:-}" ]]; then
    smtp_pass="${SMTP_RELAY_PASSWORD}"
  elif [[ "${ALLOW_PLACEHOLDER_EXTERNAL}" -eq 1 ]]; then
    smtp_pass="placeholder-smtp-$(rand_alnum 16)"
    PLACEHOLDER_WARNINGS+=("smtp-relay-password" "keycloak-smtp-password")
  else
    missing_external+=("SMTP_RELAY_PASSWORD")
    smtp_pass=""
  fi

  VAULT_ITEM_VALUES["keycloak-db-password"]="${kc_db_pass}"
  VAULT_ITEM_VALUES["scheduling-db-password"]="${sched_db_pass}"
  VAULT_ITEM_VALUES["mongodb-root-password"]="${mongo_pass}"
  VAULT_ITEM_VALUES["mongodb-keyfile"]="${mongo_keyfile}"
  VAULT_ITEM_VALUES["opensearch-username"]="${os_user}"
  VAULT_ITEM_VALUES["opensearch-password"]="${os_pass}"
  VAULT_ITEM_VALUES["redis-password"]="${redis_pass}"
  VAULT_ITEM_VALUES["rabbitmq-default-user"]="${rb_user}"
  VAULT_ITEM_VALUES["rabbitmq-default-pass"]="${rb_pass}"
  VAULT_ITEM_VALUES["azurite-audit-account"]="${az_acct}"
  VAULT_ITEM_VALUES["azurite-audit-key"]="${az_key}"
  VAULT_ITEM_VALUES["azurite-audit-connection-string"]="${az_conn}"
  VAULT_ITEM_VALUES["smtp-relay-username"]="${smtp_user}"
  VAULT_ITEM_VALUES["smtp-relay-password"]="${smtp_pass}"

  # --- Identity & OIDC clients (13) ---
  local rb_url="amqp://${rb_user}:${rb_pass}@rabbitmq.data.svc.cluster.local:5672/%2F"
  VAULT_ITEM_VALUES["keycloak-admin-password"]="$(rand_alnum 32)"
  VAULT_ITEM_VALUES["keycloak-smtp-password"]="${smtp_pass}"
  VAULT_ITEM_VALUES["keycloak-audit-rabbitmq-url"]="${rb_url}"
  VAULT_ITEM_VALUES["keycloak-client-secret-shp-api"]="$(rand_hex 16)"
  VAULT_ITEM_VALUES["keycloak-client-secret-svc-gateway"]="$(rand_hex 16)"
  VAULT_ITEM_VALUES["keycloak-client-secret-svc-scheduling"]="$(rand_hex 16)"
  VAULT_ITEM_VALUES["keycloak-client-secret-svc-clinical"]="$(rand_hex 16)"
  VAULT_ITEM_VALUES["keycloak-client-secret-svc-document"]="$(rand_hex 16)"
  VAULT_ITEM_VALUES["keycloak-client-secret-svc-notification"]="$(rand_hex 16)"
  VAULT_ITEM_VALUES["keycloak-client-secret-svc-audit"]="$(rand_hex 16)"
  VAULT_ITEM_VALUES["keycloak-client-secret-svc-ai"]="$(rand_hex 16)"
  VAULT_ITEM_VALUES["keycloak-client-secret-svc-ml"]="$(rand_hex 16)"
  VAULT_ITEM_VALUES["keycloak-client-secret-svc-keycloak"]="$(rand_hex 16)"

  # --- Application services (14) ---
  local mongo_base="mongodb://root:${mongo_pass}@mongodb-0.mongodb-headless.data.svc.cluster.local:27017"
  local mongo_qs="authSource=admin&replicaSet=rs0"
  VAULT_ITEM_VALUES["clinical-mongodb-uri"]="${mongo_base}/clinical?${mongo_qs}"
  VAULT_ITEM_VALUES["audit-mongodb-uri"]="${mongo_base}/audit?${mongo_qs}"
  VAULT_ITEM_VALUES["document-mongodb-uri"]="${mongo_base}/document?${mongo_qs}"
  VAULT_ITEM_VALUES["notification-mongodb-uri"]="${mongo_base}/notification?${mongo_qs}"
  VAULT_ITEM_VALUES["ai-mongodb-uri"]="${mongo_base}/ai?${mongo_qs}"
  VAULT_ITEM_VALUES["ml-mongodb-uri"]="${mongo_base}/ml?${mongo_qs}"
  VAULT_ITEM_VALUES["ai-rabbitmq-url"]="${rb_url}"
  VAULT_ITEM_VALUES["ml-rabbitmq-url"]="${rb_url}"
  VAULT_ITEM_VALUES["national-id-enc-key"]="$(rand_base64_nowrap 32)"
  VAULT_ITEM_VALUES["national-id-hash-key"]="$(rand_base64_nowrap 32)"

  local s3_ak s3_sk deepseek_key gemini_key
  if [[ -n "${S3_ACCESS_KEY:-}" ]]; then
    s3_ak="${S3_ACCESS_KEY}"
  elif [[ "${ALLOW_PLACEHOLDER_EXTERNAL}" -eq 1 ]]; then
    s3_ak="placeholder-s3-access-key"
    PLACEHOLDER_WARNINGS+=("s3-access-key")
  else
    missing_external+=("S3_ACCESS_KEY")
    s3_ak=""
  fi

  if [[ -n "${S3_SECRET_KEY:-}" ]]; then
    s3_sk="${S3_SECRET_KEY}"
  elif [[ "${ALLOW_PLACEHOLDER_EXTERNAL}" -eq 1 ]]; then
    s3_sk="placeholder-s3-secret-key"
    PLACEHOLDER_WARNINGS+=("s3-secret-key")
  else
    missing_external+=("S3_SECRET_KEY")
    s3_sk=""
  fi

  if [[ -n "${DEEPSEEK_API_KEY:-}" ]]; then
    deepseek_key="${DEEPSEEK_API_KEY}"
  elif [[ "${ALLOW_PLACEHOLDER_EXTERNAL}" -eq 1 ]]; then
    deepseek_key="placeholder-deepseek-api-key"
    PLACEHOLDER_WARNINGS+=("deepseek-api-key")
  else
    missing_external+=("DEEPSEEK_API_KEY")
    deepseek_key=""
  fi

  if [[ -n "${GEMINI_API_KEY:-}" ]]; then
    gemini_key="${GEMINI_API_KEY}"
  elif [[ "${ALLOW_PLACEHOLDER_EXTERNAL}" -eq 1 ]]; then
    gemini_key="placeholder-gemini-api-key"
    PLACEHOLDER_WARNINGS+=("gemini-api-key")
  elif [[ -n "${DEEPSEEK_API_KEY:-}" || "${ALLOW_EMPTY_GEMINI}" -eq 1 ]]; then
    gemini_key="disabled-gemini-api-key"
    PLACEHOLDER_WARNINGS+=("gemini-api-key")
  else
    missing_external+=("GEMINI_API_KEY")
    gemini_key=""
  fi

  VAULT_ITEM_VALUES["s3-access-key"]="${s3_ak}"
  VAULT_ITEM_VALUES["s3-secret-key"]="${s3_sk}"
  VAULT_ITEM_VALUES["deepseek-api-key"]="${deepseek_key}"
  VAULT_ITEM_VALUES["gemini-api-key"]="${gemini_key}"

  # --- Backups, immutable audit & observability (7) ---
  local backup_s3_ak backup_s3_sk audit_s3_ak audit_s3_sk
  backup_s3_ak="${BACKUP_S3_ACCESS_KEY:-${s3_ak}}"
  backup_s3_sk="${BACKUP_S3_SECRET_KEY:-${s3_sk}}"
  audit_s3_ak="${AUDIT_S3_ACCESS_KEY:-${s3_ak}}"
  audit_s3_sk="${AUDIT_S3_SECRET_KEY:-${s3_sk}}"

  if [[ "${ALLOW_PLACEHOLDER_EXTERNAL}" -eq 1 ]]; then
    [[ -n "${BACKUP_S3_ACCESS_KEY:-}" || -n "${S3_ACCESS_KEY:-}" ]] || PLACEHOLDER_WARNINGS+=("backup-s3-access-key")
    [[ -n "${BACKUP_S3_SECRET_KEY:-}" || -n "${S3_SECRET_KEY:-}" ]] || PLACEHOLDER_WARNINGS+=("backup-s3-secret-key")
    [[ -n "${AUDIT_S3_ACCESS_KEY:-}" || -n "${S3_ACCESS_KEY:-}" ]] || PLACEHOLDER_WARNINGS+=("audit-s3-access-key")
    [[ -n "${AUDIT_S3_SECRET_KEY:-}" || -n "${S3_SECRET_KEY:-}" ]] || PLACEHOLDER_WARNINGS+=("audit-s3-secret-key")
  fi

  if (( ${#missing_external[@]} > 0 )); then
    die "missing required external secret env var(s): ${missing_external[*]} (set them or pass --allow-placeholder-external for initial bring-up)"
  fi

  VAULT_ITEM_VALUES["backup-age-public-key"]="$(resolve_backup_age_public_key)"
  VAULT_ITEM_VALUES["backup-s3-access-key"]="${backup_s3_ak}"
  VAULT_ITEM_VALUES["backup-s3-secret-key"]="${backup_s3_sk}"
  VAULT_ITEM_VALUES["audit-s3-access-key"]="${audit_s3_ak}"
  VAULT_ITEM_VALUES["audit-s3-secret-key"]="${audit_s3_sk}"
  VAULT_ITEM_VALUES["grafana-admin-user"]="${GRAFANA_ADMIN_USER:-admin}"
  VAULT_ITEM_VALUES["grafana-admin-password"]="$(rand_alnum 32)"
}

oci_cmd() {
  local args=(oci)
  if [[ -n "${OCI_CONFIG}" && -r "${OCI_CONFIG}" ]]; then
    args+=(--config-file "${OCI_CONFIG}" --profile "${OCI_PROFILE}")
  fi
  "${args[@]}" "$@"
}

discover_master_key_ocid() {
  local vault_ocid="$1"
  local compartment_ocid="$2"
  local mgmt_endpoint key_id

  mgmt_endpoint="$(oci_cmd kms management vault get \
    --vault-id "${vault_ocid}" \
    --query 'data."management-endpoint"' \
    --raw-output)"
  [[ -n "${mgmt_endpoint}" && "${mgmt_endpoint}" != "null" ]] || die "failed to resolve management-endpoint for vault ${vault_ocid}"

  key_id="$(oci_cmd kms management key list \
    --compartment-id "${compartment_ocid}" \
    --endpoint "${mgmt_endpoint}" \
    --all \
    --output json | jq -r '[(.data // [])[] | select(."lifecycle-state" == "ENABLED")][0].id // empty')"
  [[ -n "${key_id}" ]] || die "no ENABLED master key found in vault ${vault_ocid} (pass --key-ocid explicitly)"
  printf '%s' "${key_id}"
}

load_existing_secrets() {
  EXISTING_VAULT_ITEMS=()
  local list_json sname sid
  list_json="$(oci_cmd vault secret list \
    --compartment-id "${COMPARTMENT_OCID}" \
    --vault-id "${VAULT_OCID}" \
    --all \
    --output json)"

  while IFS=$'\t' read -r sname sid; do
    [[ -n "${sname}" ]] || continue
    EXISTING_VAULT_ITEMS["${sname}"]="${sid}"
  done < <(printf '%s' "${list_json}" | jq -r '(.data // [])[] | select(."lifecycle-state" == "ACTIVE") | [."secret-name", .id] | @tsv')
}

validate_derived_secret_consistency() {
  if [[ "${ROTATE}" -eq 1 ]]; then
    return 0
  fi

  local conflicts=()
  local derived parent
  for derived in "${VAULT_ITEM_NAMES[@]}"; do
    parent="${DERIVED_SECRET_PARENTS[${derived}]:-}"
    [[ -n "${parent}" ]] || continue
    if [[ -z "${EXISTING_VAULT_ITEMS[${derived}]:-}" && -n "${EXISTING_VAULT_ITEMS[${parent}]:-}" ]]; then
      conflicts+=("${derived} (parent '${parent}' already exists)")
    fi
  done

  if (( ${#conflicts[@]} > 0 )); then
    local joined
    joined="$(printf '%s; ' "${conflicts[@]}")"
    joined="${joined%; }"
    die "refusing partial bootstrap: derived secret(s) would be created with newly generated credentials while their parent secret(s) already exist in Vault and would be skipped, which would desync URIs/passwords: ${joined}. Re-run with --rotate to update parent and derived secrets together, or fetch the existing parent secret(s) from OCI Vault and create the missing derived secret(s) manually."
  fi
}

write_create_payload() {
  local payload_file="$1"
  local item_name="$2"
  local item_val="$3"

  # Stream secret via bash builtin printf -> base64 -> jq stdin so the value
  # never appears in process argv (ps).
  umask 077
  printf '%s' "${item_val}" | base64 | tr -d '\n\r' | jq -Rs \
    --arg compartmentId "${COMPARTMENT_OCID}" \
    --arg vaultId "${VAULT_OCID}" \
    --arg keyId "${KEY_OCID}" \
    --arg secretName "${item_name}" \
    --arg description "Managed by bootstrap-oci-vault-secrets.sh (SHP OCI)" \
    '{
      compartmentId: $compartmentId,
      vaultId: $vaultId,
      keyId: $keyId,
      secretName: $secretName,
      secretContentContent: .,
      description: $description
    }' > "${payload_file}"
  chmod 600 "${payload_file}"
}

write_update_payload() {
  local payload_file="$1"
  local item_id="$2"
  local item_val="$3"

  umask 077
  printf '%s' "${item_val}" | base64 | tr -d '\n\r' | jq -Rs \
    --arg secretId "${item_id}" \
    '{
      secretId: $secretId,
      secretContentContent: .
    }' > "${payload_file}"
  chmod 600 "${payload_file}"
}

upload_create_secret() {
  local item_name="$1"
  local item_val="$2"
  ensure_work_tmpdir
  local payload_file="${WORK_TMPDIR}/create-${item_name}.json"
  write_create_payload "${payload_file}" "${item_name}" "${item_val}"
  oci_cmd vault secret create-base64 --from-json "file://${payload_file}" >/dev/null
  rm -f "${payload_file}"
}

upload_update_secret() {
  local item_name="$1"
  local item_id="$2"
  local item_val="$3"
  ensure_work_tmpdir
  local payload_file="${WORK_TMPDIR}/update-${item_name}.json"
  write_update_payload "${payload_file}" "${item_id}" "${item_val}"
  oci_cmd vault secret update-base64 --from-json "file://${payload_file}" >/dev/null
  rm -f "${payload_file}"
}

parse_args() {
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --vault-ocid)
        [[ $# -ge 2 ]] || die "--vault-ocid requires a value"
        VAULT_OCID="$2"; shift 2 ;;
      --key-ocid)
        [[ $# -ge 2 ]] || die "--key-ocid requires a value"
        KEY_OCID="$2"; shift 2 ;;
      --compartment-ocid)
        [[ $# -ge 2 ]] || die "--compartment-ocid requires a value"
        COMPARTMENT_OCID="$2"; shift 2 ;;
      --oci-config)
        [[ $# -ge 2 ]] || die "--oci-config requires a value"
        OCI_CONFIG="$2"; shift 2 ;;
      --oci-profile)
        [[ $# -ge 2 ]] || die "--oci-profile requires a value"
        OCI_PROFILE="$2"; shift 2 ;;
      --age-key-out)
        [[ $# -ge 2 ]] || die "--age-key-out requires a value"
        AGE_KEY_OUT="$2"; shift 2 ;;
      --allow-placeholder-external)
        ALLOW_PLACEHOLDER_EXTERNAL=1; shift ;;
      --allow-empty-gemini)
        ALLOW_EMPTY_GEMINI=1; shift ;;
      --rotate)
        ROTATE=1; shift ;;
      --dry-run)
        DRY_RUN=1; shift ;;
      --self-test)
        SELF_TEST=1; shift ;;
      -h|--help)
        usage; exit 0 ;;
      *)
        die "unknown option: $1 (use --help for usage)" ;;
    esac
  done
}

run_self_test() {
  local self_path
  self_path="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/$(basename "${BASH_SOURCE[0]}")"

  require_cmd openssl
  require_cmd jq
  require_cmd base64

  ensure_work_tmpdir
  local test_dir="${WORK_TMPDIR}/selftest"
  mkdir -p "${test_dir}"

  log "self-test 1/5: exact 48 secret names and zero duplicates"
  [[ "${#VAULT_ITEM_NAMES[@]}" -eq 48 ]] || die "self-test 1 failed: expected 48 secrets, got ${#VAULT_ITEM_NAMES[@]}"
  local unique_count
  unique_count="$(printf '%s\n' "${VAULT_ITEM_NAMES[@]}" | sort -u | wc -l | tr -d ' ')"
  [[ "${unique_count}" -eq 48 ]] || die "self-test 1 failed: duplicate secret names found (${unique_count}/48 unique)"

  log "self-test 2/5: secret generation, URI safety, OpenSearch complexity, and Azurite connection string"
  (
    export SMTP_RELAY_USERNAME="test-smtp-user"
    export SMTP_RELAY_PASSWORD="test-smtp-value-001"
    export S3_ACCESS_KEY="test-s3-access-001"
    export S3_SECRET_KEY="test-s3-secret-001"
    export DEEPSEEK_API_KEY="test-deepseek-value-001"
    export GEMINI_API_KEY="test-gemini-value-001"
    export BACKUP_AGE_PUBLIC_KEY="age1testpublickey0000000000000000000000000000000000000000000000"

    build_all_secrets

    local name val
    for name in "${VAULT_ITEM_NAMES[@]}"; do
      [[ -n "${VAULT_ITEM_VALUES[${name}]:-}" ]] || die "self-test 2 failed: empty value for ${name}"
    done
    [[ "${#VAULT_ITEM_VALUES[@]}" -eq 48 ]] || die "self-test 2 failed: expected 48 populated values, got ${#VAULT_ITEM_VALUES[@]}"

    # URL-safe passwords must contain no @:/?# characters that break URIs
    for name in keycloak-db-password scheduling-db-password mongodb-root-password redis-password rabbitmq-default-pass keycloak-admin-password grafana-admin-password; do
      val="${VAULT_ITEM_VALUES[${name}]}"
      [[ "${#val}" -eq 32 ]] || die "self-test 2 failed: ${name} length=${#val}, expected 32"
      [[ "${val}" =~ ^[A-Za-z0-9]+$ ]] || die "self-test 2 failed: ${name} contains non-alnum chars"
    done

    # MongoDB keyfile: 756 bytes base64 = 1008 chars, zero whitespace
    val="${VAULT_ITEM_VALUES[mongodb-keyfile]}"
    [[ "${#val}" -eq 1008 ]] || die "self-test 2 failed: mongodb-keyfile length=${#val}, expected 1008"
    [[ "${val}" != *[[:space:]]* ]] || die "self-test 2 failed: mongodb-keyfile contains whitespace"

    # OpenSearch password: 32 chars with upper, lower, digit, symbol
    val="${VAULT_ITEM_VALUES[opensearch-password]}"
    [[ "${#val}" -eq 32 ]] || die "self-test 2 failed: opensearch-password length=${#val}, expected 32"
    [[ "${val}" =~ [A-Z] && "${val}" =~ [a-z] && "${val}" =~ [0-9] && "${val}" =~ [!%\^*+=-_] ]] || die "self-test 2 failed: opensearch-password lacks required char classes"

    # MongoDB URIs and RabbitMQ URLs match exact format and share base passwords
    local mongo_p="${VAULT_ITEM_VALUES[mongodb-root-password]}"
    local rb_u="${VAULT_ITEM_VALUES[rabbitmq-default-user]}"
    local rb_p="${VAULT_ITEM_VALUES[rabbitmq-default-pass]}"
    local db
    for db in clinical audit document notification ai ml; do
      local expected_uri="mongodb://root:${mongo_p}@mongodb-0.mongodb-headless.data.svc.cluster.local:27017/${db}?authSource=admin&replicaSet=rs0"
      [[ "${VAULT_ITEM_VALUES[${db}-mongodb-uri]}" == "${expected_uri}" ]] || die "self-test 2 failed: ${db}-mongodb-uri mismatch"
    done
    local expected_amqp="amqp://${rb_u}:${rb_p}@rabbitmq.data.svc.cluster.local:5672/%2F"
    for name in keycloak-audit-rabbitmq-url ai-rabbitmq-url ml-rabbitmq-url; do
      [[ "${VAULT_ITEM_VALUES[${name}]}" == "${expected_amqp}" ]] || die "self-test 2 failed: ${name} mismatch"
    done

    # Azurite connection string format
    local az_a="${VAULT_ITEM_VALUES[azurite-audit-account]}"
    local az_k="${VAULT_ITEM_VALUES[azurite-audit-key]}"
    local expected_az="DefaultEndpointsProtocol=http;AccountName=${az_a};AccountKey=${az_k};BlobEndpoint=http://azurite.data.svc.cluster.local:10000/${az_a};"
    [[ "${VAULT_ITEM_VALUES[azurite-audit-connection-string]}" == "${expected_az}" ]] || die "self-test 2 failed: azurite-audit-connection-string mismatch"

    # Keycloak SMTP password matches SMTP relay password
    [[ "${VAULT_ITEM_VALUES[keycloak-smtp-password]}" == "${VAULT_ITEM_VALUES[smtp-relay-password]}" ]] || die "self-test 2 failed: keycloak-smtp-password mismatch"

    # National ID keys: both must be 32-byte base64 (44 chars, 32 decoded bytes)
    local nid_key nid_bytes
    for nid_key in national-id-enc-key national-id-hash-key; do
      val="${VAULT_ITEM_VALUES[${nid_key}]}"
      [[ "${#val}" -eq 44 ]] || die "self-test 2 failed: ${nid_key} length=${#val}, expected 44"
      nid_bytes="$(printf '%s' "${val}" | base64 -d | wc -c | tr -d ' ')"
      [[ "${nid_bytes}" -eq 32 ]] || die "self-test 2 failed: ${nid_key} decoded bytes=${nid_bytes}, expected 32"
    done

    # Backup/audit S3 keys inherit S3_ACCESS_KEY / S3_SECRET_KEY by default
    [[ "${VAULT_ITEM_VALUES[backup-s3-access-key]}" == "test-s3-access-001" ]] || die "self-test 2 failed: backup-s3-access-key default"
    [[ "${VAULT_ITEM_VALUES[audit-s3-secret-key]}" == "test-s3-secret-001" ]] || die "self-test 2 failed: audit-s3-secret-key default"
  )

  log "self-test 3/5: existing age key file is read without overwriting"
  local fake_age_file="${test_dir}/existing-age.key"
  cat > "${fake_age_file}" <<'EOF'
# created: 2026-12-19T00:00:00Z
# public key: age1existingkey0000000000000000000000000000000000000000000000000
AGE-TEST-KEY-PLACEHOLDER-DO-NOT-USE
EOF
  chmod 600 "${fake_age_file}"
  local before_hash after_hash got_pub
  before_hash="$(sha256sum "${fake_age_file}" | awk '{print $1}')"
  got_pub="$(BACKUP_AGE_PUBLIC_KEY="" AGE_KEY_OUT="${fake_age_file}" resolve_backup_age_public_key)"
  after_hash="$(sha256sum "${fake_age_file}" | awk '{print $1}')"
  [[ "${got_pub}" == "age1existingkey0000000000000000000000000000000000000000000000000" ]] || die "self-test 3 failed: unexpected public key '${got_pub}'"
  [[ "${before_hash}" == "${after_hash}" ]] || die "self-test 3 failed: existing age key file was modified"

  log "self-test 4/5: umask 077 temp JSON payload formatting and base64 round-trip"
  local payload_file="${test_dir}/test-payload.json"
  COMPARTMENT_OCID="ocid1.compartment.oc1..dummy0000000000000000"
  VAULT_OCID="ocid1.vault.oc1.test.dummy0000000000000000"
  KEY_OCID="ocid1.key.oc1.test.dummy0000000000000000"
  write_create_payload "${payload_file}" "sample-secret" "sample-value-with-specials-!%^*+"
  local mode decoded
  mode="$(stat -c '%a' "${payload_file}")"
  [[ "${mode}" == "600" ]] || die "self-test 4 failed: payload file mode=${mode}, expected 600"
  decoded="$(jq -r '.secretContentContent' "${payload_file}" | base64 -d)"
  [[ "${decoded}" == "sample-value-with-specials-!%^*+" ]] || die "self-test 4 failed: base64 round-trip mismatch"
  [[ "$(jq -r '.secretName' "${payload_file}")" == "sample-secret" ]] || die "self-test 4 failed: secretName mismatch"

  log "self-test 5/5: mocked OCI CLI end-to-end (--dry-run zero leakage, idempotent skip, --rotate, and partial-bootstrap guard)"
  local mock_bin="${test_dir}/bin"
  local mock_log="${test_dir}/oci-calls.log"
  local fake_oci_cfg="${test_dir}/oci.config"
  mkdir -p "${mock_bin}"
  cat > "${fake_oci_cfg}" <<'EOF'
[DEFAULT]
tenancy=ocid1.tenancy.oc1..dummy0000000000000000
region=ap-singapore-1
EOF
  cat > "${mock_bin}/oci" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
echo "$*" >> "${MOCK_OCI_LOG}"
case "$*" in
  *"kms management vault get"*)
    printf '%s\n' "https://example-management.kms.ap-singapore-1.oraclecloud.com"
    ;;
  *"kms management key list"*)
    printf '%s\n' '{"data":[{"id":"ocid1.key.oc1.test.dummy0000000000000000","lifecycle-state":"ENABLED"}]}'
    ;;
  *"vault secret list"*)
    if [[ -n "${MOCK_SECRET_LIST_JSON:-}" ]]; then
      printf '%s\n' "${MOCK_SECRET_LIST_JSON}"
    else
      printf '%s\n' '{"data":[{"secret-name":"keycloak-db-password","id":"ocid1.vaultsecret.oc1.test.dummy0000000000000000","lifecycle-state":"ACTIVE"}]}'
    fi
    ;;
  *"vault secret create-base64"*|*"vault secret update-base64"*)
    # Verify --from-json file://... is used and the file exists with 0600 permissions
    json_arg=""
    while [[ $# -gt 0 ]]; do
      if [[ "$1" == "--from-json" ]]; then
        json_arg="$2"
        break
      fi
      shift
    done
    [[ "${json_arg}" == file://* ]] || { echo "missing file:// --from-json" >&2; exit 2; }
    fpath="${json_arg#file://}"
    [[ -f "${fpath}" ]] || { echo "missing payload file ${fpath}" >&2; exit 2; }
    [[ "$(stat -c '%a' "${fpath}")" == "600" ]] || { echo "payload file not 0600" >&2; exit 2; }
    printf '%s\n' '{"data":{"id":"ocid1.vaultsecret.oc1.test.dummy0000000000000000"}}'
    ;;
  *)
    echo "unexpected oci invocation: $*" >&2
    exit 2
    ;;
esac
EOF
  chmod +x "${mock_bin}/oci"

  local sentinel_smtp="sentinel-smtp-never-leak-987654"
  local sentinel_s3="sentinel-s3-never-leak-987654"
  local sentinel_llm="sentinel-llm-never-leak-987654"

  # 5a: --dry-run must NOT call create/update and must NEVER leak secret values
  : > "${mock_log}"
  local dry_out
  dry_out="$(PATH="${mock_bin}:${PATH}" MOCK_OCI_LOG="${mock_log}" \
    SMTP_RELAY_USERNAME="test-smtp-user" \
    SMTP_RELAY_PASSWORD="${sentinel_smtp}" \
    S3_ACCESS_KEY="test-s3-access" \
    S3_SECRET_KEY="${sentinel_s3}" \
    DEEPSEEK_API_KEY="${sentinel_llm}" \
    GEMINI_API_KEY="test-gemini-val" \
    BACKUP_AGE_PUBLIC_KEY="age1testpublickey0000000000000000000000000000000000000000000000" \
    "${self_path}" \
      --oci-config "${fake_oci_cfg}" \
      --vault-ocid "ocid1.vault.oc1.test.dummy0000000000000000" \
      --dry-run 2>&1)"

  if printf '%s\n' "${dry_out}" | grep -qE "${sentinel_smtp}|${sentinel_s3}|${sentinel_llm}"; then
    die "self-test 5a failed: secret value leaked in --dry-run output!"
  fi
  if grep -qE "create-base64|update-base64" "${mock_log}"; then
    die "self-test 5a failed: --dry-run invoked write API"
  fi
  printf '%s\n' "${dry_out}" | grep -q 'SKIP (exists).*keycloak-db-password' || die "self-test 5a failed: expected SKIP for existing secret"
  printf '%s\n' "${dry_out}" | grep -q 'CREATE.*scheduling-db-password' || die "self-test 5a failed: expected CREATE for new secret"

  # 5b: Normal run creates 47 and skips 1 existing
  : > "${mock_log}"
  PATH="${mock_bin}:${PATH}" MOCK_OCI_LOG="${mock_log}" \
    BACKUP_AGE_PUBLIC_KEY="age1testpublickey0000000000000000000000000000000000000000000000" \
    "${self_path}" \
      --oci-config "${fake_oci_cfg}" \
      --vault-ocid "ocid1.vault.oc1.test.dummy0000000000000000" \
      --allow-placeholder-external >/dev/null 2>&1
  local create_cnt update_cnt
  create_cnt="$(grep -c 'vault secret create-base64' "${mock_log}" || true)"
  update_cnt="$(grep -c 'vault secret update-base64' "${mock_log}" || true)"
  [[ "${create_cnt}" -eq 47 && "${update_cnt}" -eq 0 ]] || die "self-test 5b failed: expected 47 creates and 0 updates, got ${create_cnt}/${update_cnt}"

  # 5c: --rotate creates 47 and updates 1 existing
  : > "${mock_log}"
  PATH="${mock_bin}:${PATH}" MOCK_OCI_LOG="${mock_log}" \
    BACKUP_AGE_PUBLIC_KEY="age1testpublickey0000000000000000000000000000000000000000000000" \
    "${self_path}" \
      --oci-config "${fake_oci_cfg}" \
      --vault-ocid "ocid1.vault.oc1.test.dummy0000000000000000" \
      --allow-placeholder-external \
      --rotate >/dev/null 2>&1
  create_cnt="$(grep -c 'vault secret create-base64' "${mock_log}" || true)"
  update_cnt="$(grep -c 'vault secret update-base64' "${mock_log}" || true)"
  [[ "${create_cnt}" -eq 47 && "${update_cnt}" -eq 1 ]] || die "self-test 5c failed: expected 47 creates and 1 update, got ${create_cnt}/${update_cnt}"

  # 5d: Partial bootstrap with existing parent password and missing derived URI must refuse without --rotate
  : > "${mock_log}"
  local partial_json='{"data":[{"secret-name":"mongodb-root-password","id":"ocid1.vaultsecret.oc1.test.dummy0000000000000000","lifecycle-state":"ACTIVE"}]}'
  local partial_out=""
  if partial_out="$(PATH="${mock_bin}:${PATH}" MOCK_OCI_LOG="${mock_log}" \
    MOCK_SECRET_LIST_JSON="${partial_json}" \
    BACKUP_AGE_PUBLIC_KEY="age1testpublickey0000000000000000000000000000000000000000000000" \
    "${self_path}" \
      --oci-config "${fake_oci_cfg}" \
      --vault-ocid "ocid1.vault.oc1.test.dummy0000000000000000" \
      --allow-placeholder-external 2>&1)"; then
    die "self-test 5d failed: expected refusal when parent secret exists and derived URI is missing without --rotate"
  fi
  printf '%s\n' "${partial_out}" | grep -q "refusing partial bootstrap" || die "self-test 5d failed: missing refusal error message (got: ${partial_out})"
  printf '%s\n' "${partial_out}" | grep -q "clinical-mongodb-uri" || die "self-test 5d failed: error did not name missing derived secret"
  if grep -qE "create-base64|update-base64" "${mock_log}"; then
    die "self-test 5d failed: refused partial bootstrap must not invoke write APIs"
  fi

  # 5e: Partial bootstrap succeeds when --rotate is explicitly passed
  : > "${mock_log}"
  PATH="${mock_bin}:${PATH}" MOCK_OCI_LOG="${mock_log}" \
    MOCK_SECRET_LIST_JSON="${partial_json}" \
    BACKUP_AGE_PUBLIC_KEY="age1testpublickey0000000000000000000000000000000000000000000000" \
    "${self_path}" \
      --oci-config "${fake_oci_cfg}" \
      --vault-ocid "ocid1.vault.oc1.test.dummy0000000000000000" \
      --allow-placeholder-external \
      --rotate >/dev/null 2>&1
  create_cnt="$(grep -c 'vault secret create-base64' "${mock_log}" || true)"
  update_cnt="$(grep -c 'vault secret update-base64' "${mock_log}" || true)"
  [[ "${create_cnt}" -eq 47 && "${update_cnt}" -eq 1 ]] || die "self-test 5e failed: expected 47 creates and 1 update with --rotate, got ${create_cnt}/${update_cnt}"

  log "all 5 self-tests passed!"
}

main() {
  parse_args "$@"

  if [[ "${SELF_TEST}" -eq 1 ]]; then
    run_self_test
    exit 0
  fi

  require_cmd openssl
  require_cmd jq
  require_cmd base64

  OCI_CONFIG="$(expand_tilde "${OCI_CONFIG}")"

  if [[ -z "${COMPARTMENT_OCID}" && -r "${OCI_CONFIG}" ]]; then
    COMPARTMENT_OCID="$(parse_oci_config_key "${OCI_CONFIG}" "${OCI_PROFILE}" "tenancy" || true)"
  fi

  if [[ "${DRY_RUN}" -eq 0 ]]; then
    require_cmd oci
    [[ -n "${VAULT_OCID}" ]] || die "--vault-ocid (or OCI_VAULT_OCID) is required"
    [[ -n "${COMPARTMENT_OCID}" ]] || die "--compartment-ocid (or OCI_COMPARTMENT_OCID / tenancy in ${OCI_CONFIG}) is required"
  fi

  # Generate/resolve all 48 secrets in memory (never printed)
  build_all_secrets

  local queried_oci=0
  if [[ -n "${VAULT_OCID}" && -n "${COMPARTMENT_OCID}" ]] && command -v oci >/dev/null 2>&1; then
    if [[ -z "${KEY_OCID}" ]]; then
      KEY_OCID="$(discover_master_key_ocid "${VAULT_OCID}" "${COMPARTMENT_OCID}")"
      log "auto-discovered master key OCID: ${KEY_OCID}"
    fi
    load_existing_secrets
    queried_oci=1
    validate_derived_secret_consistency
  elif [[ "${DRY_RUN}" -eq 1 ]]; then
    log "[dry-run] OCI CLI / vault OCID not configured; showing offline plan (assuming 0 existing secrets)"
  fi

  local created=0 skipped=0 updated=0
  local name action existing_id

  log "planning ${#VAULT_ITEM_NAMES[@]} OCI Vault secrets (rotate=${ROTATE}, dry_run=${DRY_RUN}, oci_queried=${queried_oci})"

  for name in "${VAULT_ITEM_NAMES[@]}"; do
    existing_id="${EXISTING_VAULT_ITEMS[${name}]:-}"
    if [[ -n "${existing_id}" ]]; then
      if [[ "${ROTATE}" -eq 1 ]]; then
        action="UPDATE"
      else
        action="SKIP (exists)"
      fi
    else
      action="CREATE"
    fi

    if [[ "${DRY_RUN}" -eq 1 ]]; then
      printf '  %-15s %s\n' "${action}" "${name}"
      case "${action}" in
        CREATE) created=$((created + 1)) ;;
        UPDATE) updated=$((updated + 1)) ;;
        *)      skipped=$((skipped + 1)) ;;
      esac
      continue
    fi

    case "${action}" in
      CREATE)
        upload_create_secret "${name}" "${VAULT_ITEM_VALUES[${name}]}"
        printf '  %-15s %s\n' "CREATED" "${name}"
        created=$((created + 1))
        ;;
      UPDATE)
        upload_update_secret "${name}" "${existing_id}" "${VAULT_ITEM_VALUES[${name}]}"
        printf '  %-15s %s\n' "UPDATED" "${name}"
        updated=$((updated + 1))
        ;;
      *)
        printf '  %-15s %s\n' "SKIP (exists)" "${name}"
        skipped=$((skipped + 1))
        ;;
    esac
  done

  log "summary: total=${#VAULT_ITEM_NAMES[@]} created=${created} updated=${updated} skipped=${skipped}"

  if (( ${#PLACEHOLDER_WARNINGS[@]} > 0 )); then
    warn "the following external secret(s) were populated with placeholder values and MUST be updated with real credentials before production use:"
    local pw
    for pw in "${PLACEHOLDER_WARNINGS[@]}"; do
      warn "  - ${pw}"
    done
  fi
}

main "$@"
