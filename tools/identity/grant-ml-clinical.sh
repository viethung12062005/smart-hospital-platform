#!/usr/bin/env bash
# Idempotently grant svc-ml permission to call clinical's /internal endpoints (C34 consent check)
# on an EXISTING live Keycloak realm, matching the generated realm from identity/realm/services.json:
#   1. Attach optional client scope `call-clinical` to client `svc-ml`.
#   2. Assign realm role `internal.clinical` to `service-account-svc-ml`.
#   3. Add single-target client policy `shp-reject-call-clinical-plus-call-scheduling` if missing.
#
# Usage (through kubectl port-forward to Keycloak, never exposing /admin publicly):
#   KEYCLOAK_SERVER=http://localhost:8080/idp \
#   KEYCLOAK_ADMIN_USER=admin \
#   KEYCLOAK_ADMIN_PASSWORD=... \
#   bash tools/identity/grant-ml-clinical.sh [--dry-run]
#
# Or executing kcadm.sh inside a Keycloak pod (local kind or cluster):
#   KCADM_CMD="kubectl -n shp-iam exec -i deploy/keycloak -- /opt/keycloak/bin/kcadm.sh" \
#   KEYCLOAK_SERVER=http://localhost:8080/idp \
#   KEYCLOAK_ADMIN_PASSWORD=... \
#   bash tools/identity/grant-ml-clinical.sh [--dry-run]
set -euo pipefail

DRY_RUN=false
if [[ "${1:-}" == "--dry-run" ]]; then
  DRY_RUN=true
elif [[ -n "${1:-}" ]]; then
  echo "Usage: $0 [--dry-run]" >&2
  exit 2
fi

KEYCLOAK_SERVER="${KEYCLOAK_SERVER:-http://localhost:8080}"
KEYCLOAK_REALM="${KEYCLOAK_REALM:-shp}"
KEYCLOAK_ADMIN_REALM="${KEYCLOAK_ADMIN_REALM:-master}"
KEYCLOAK_ADMIN_USER="${KEYCLOAK_ADMIN_USER:-admin}"
KCADM_CMD="${KCADM_CMD:-/opt/keycloak/bin/kcadm.sh}"

if [[ -z "${KEYCLOAK_ADMIN_PASSWORD:-}" ]]; then
  echo "KEYCLOAK_ADMIN_PASSWORD must be set in the environment (never pass on argv)." >&2
  exit 2
fi

# shellcheck disable=SC2086
kcadm() { ${KCADM_CMD} "$@"; }

# Authenticate using stdin so the password is not exposed in process arguments.
printf '%s\n' "${KEYCLOAK_ADMIN_PASSWORD}" | \
  kcadm config credentials \
    --server "${KEYCLOAK_SERVER}" \
    --realm "${KEYCLOAK_ADMIN_REALM}" \
    --user "${KEYCLOAK_ADMIN_USER}" >/dev/null

# 1. Resolve svc-ml client UUID and call-clinical scope UUID.
ml_cid="$(kcadm get clients -r "${KEYCLOAK_REALM}" -q clientId=svc-ml --fields id \
  | python3 -c 'import json,sys; d=json.load(sys.stdin); print(d[0]["id"] if d else "")')"
if [[ -z "${ml_cid}" ]]; then
  echo "Client svc-ml not found in realm ${KEYCLOAK_REALM}" >&2
  exit 1
fi

scope_id="$(kcadm get client-scopes -r "${KEYCLOAK_REALM}" --fields id,name \
  | python3 -c 'import json,sys; d=json.load(sys.stdin); print(next((s["id"] for s in d if s.get("name")=="call-clinical"), ""))')"
if [[ -z "${scope_id}" ]]; then
  echo "Client scope call-clinical not found in realm ${KEYCLOAK_REALM}" >&2
  exit 1
fi

has_scope="$(kcadm get "clients/${ml_cid}/optional-client-scopes" -r "${KEYCLOAK_REALM}" --fields name \
  | python3 -c 'import json,sys; print("yes" if any(s.get("name")=="call-clinical" for s in json.load(sys.stdin)) else "no")')"
if [[ "${has_scope}" == "yes" ]]; then
  echo "[ok] svc-ml already has optional client scope call-clinical"
elif [[ "${DRY_RUN}" == "true" ]]; then
  echo "[dry-run] would attach optional client scope call-clinical (${scope_id}) to svc-ml (${ml_cid})"
else
  kcadm update "clients/${ml_cid}/optional-client-scopes/${scope_id}" -r "${KEYCLOAK_REALM}"
  echo "[applied] attached optional client scope call-clinical to svc-ml"
fi

# 2. Ensure service-account-svc-ml holds realm role internal.clinical.
has_role="$(kcadm get-roles -r "${KEYCLOAK_REALM}" --uusername service-account-svc-ml --fields name \
  | python3 -c 'import json,sys; print("yes" if any(r.get("name")=="internal.clinical" for r in json.load(sys.stdin)) else "no")')"
if [[ "${has_role}" == "yes" ]]; then
  echo "[ok] service-account-svc-ml already has realm role internal.clinical"
elif [[ "${DRY_RUN}" == "true" ]]; then
  echo "[dry-run] would add realm role internal.clinical to service-account-svc-ml"
else
  kcadm add-roles -r "${KEYCLOAK_REALM}" --uusername service-account-svc-ml --rolename internal.clinical
  echo "[applied] added realm role internal.clinical to service-account-svc-ml"
fi

# 3. Ensure single-target policy shp-reject-call-clinical-plus-call-scheduling is present.
policies_json="$(kcadm get client-policies/policies -r "${KEYCLOAK_REALM}")"
updated_policies="$(printf '%s' "${policies_json}" | python3 -c '
import json, sys
doc = json.load(sys.stdin)
policies = doc.get("policies", [])
name = "shp-reject-call-clinical-plus-call-scheduling"
if any(p.get("name") == name for p in policies):
    print("UNCHANGED")
    sys.exit(0)
policies.append({
    "name": name,
    "description": "Reject client_credentials tokens requesting both call-clinical and call-scheduling",
    "enabled": True,
    "mode": "STRICT",
    "conditions": [
        {"condition": "grant-type", "configuration": {"grant-types": ["client_credentials"]}},
        {"condition": "client-scopes", "configuration": {"type": "Optional", "scopes": ["call-clinical"], "is-negative-logic": False}},
        {"condition": "client-scopes", "configuration": {"type": "Optional", "scopes": ["call-scheduling"], "is-negative-logic": False}},
    ],
    "profiles": ["shp-reject-target-request"],
})
doc["policies"] = policies
print(json.dumps(doc))
')"

if [[ "${updated_policies}" == "UNCHANGED" ]]; then
  echo "[ok] client policy shp-reject-call-clinical-plus-call-scheduling already present"
elif [[ "${DRY_RUN}" == "true" ]]; then
  echo "[dry-run] would add client policy shp-reject-call-clinical-plus-call-scheduling"
else
  printf '%s' "${updated_policies}" | kcadm update client-policies/policies -r "${KEYCLOAK_REALM}" -f -
  echo "[applied] added client policy shp-reject-call-clinical-plus-call-scheduling"
fi
