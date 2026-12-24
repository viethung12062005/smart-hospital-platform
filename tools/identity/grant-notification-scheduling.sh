#!/usr/bin/env bash
# Idempotently grant svc-notification permission to call scheduling's /internal endpoints (S18 appointment check for
# reminders) on an EXISTING live Keycloak realm, matching the generated realm in identity/realm/dist/:
#   1. Attach optional client scope `call-scheduling` to client `svc-notification`.
#   2. Assign realm role `internal.scheduling` to `service-account-svc-notification`.
#   3. Add single-target client policy `shp-reject-call-notification-plus-call-scheduling` if missing or different.
# The realm import skips an existing realm, so a live realm needs this script. A fresh realm gets the grants from the
# import and this script changes nothing there ([ok] lines only).
#
# Usage (through kubectl port-forward to Keycloak, never exposing /admin publicly):
#   KEYCLOAK_SERVER=http://localhost:8080/idp \
#   KEYCLOAK_ADMIN_USER=admin \
#   KEYCLOAK_ADMIN_PASSWORD=... \
#   bash tools/identity/grant-notification-scheduling.sh [--dry-run]
#
# KCADM_CMD must end with the kcadm.sh path. Or executing kcadm.sh inside a Keycloak pod (local kind or cluster):
#   KCADM_CMD="kubectl -n shp-iam exec -i deploy/keycloak -- /opt/keycloak/bin/kcadm.sh" \
#   KEYCLOAK_SERVER=http://localhost:8080/idp \
#   KEYCLOAK_ADMIN_PASSWORD=... \
#   bash tools/identity/grant-notification-scheduling.sh [--dry-run]
#
# The admin token goes to a temporary kcadm config file next to kcadm, removed on exit. Its directory must be
# writable there: set KCADM_CONFIG_DIR if /tmp is not. This script is the same shape as grant-ml-clinical.sh; they
# stay separate because each one names its own policy and scopes.
# Undo (by hand, in the admin console): remove call-scheduling from svc-notification, remove internal.scheduling from
# service-account-svc-notification, and delete the policy shp-reject-call-notification-plus-call-scheduling.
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

KCADM_CONFIG="${KCADM_CONFIG_DIR:-/tmp}/kcadm-grant-notification-$$-${RANDOM}.config"

# kcadm reads the password from a console, --password or KC_CLI_PASSWORD, never from a pipe. A small shell next to
# kcadm (in the pod with kubectl exec) turns stdin into KC_CLI_PASSWORD, so the password is in no process argument.
read -r -a kcadm_words <<<"${KCADM_CMD}"
kcadm_bin="${kcadm_words[-1]}"
unset 'kcadm_words[-1]'

# Runs a command where kcadm runs. A one-word KCADM_CMD leaves no prefix, and bash < 4.4 treats a plain
# "${kcadm_words[@]}" of an empty array as an unbound variable.
beside_kcadm() { ${kcadm_words[@]+"${kcadm_words[@]}"} "$@"; }
kcadm() { beside_kcadm "${kcadm_bin}" "$@" --config "${KCADM_CONFIG}"; }
remove_config() {
  beside_kcadm rm -f "${KCADM_CONFIG}" </dev/null \
    || echo "WARNING: could not remove ${KCADM_CONFIG} next to kcadm; it can hold an admin token, remove it." >&2
}
trap remove_config EXIT

# shellcheck disable=SC2016
printf '%s\n' "${KEYCLOAK_ADMIN_PASSWORD}" | \
  beside_kcadm sh -c 'IFS= read -r KC_CLI_PASSWORD; export KC_CLI_PASSWORD; exec "$0" "$@"' "${kcadm_bin}" \
    config credentials \
    --server "${KEYCLOAK_SERVER}" \
    --realm "${KEYCLOAK_ADMIN_REALM}" \
    --user "${KEYCLOAK_ADMIN_USER}" \
    --config "${KCADM_CONFIG}" >/dev/null

# 1. Resolve svc-notification client UUID and call-scheduling scope UUID.
notif_cid="$(kcadm get clients -r "${KEYCLOAK_REALM}" -q clientId=svc-notification --fields id \
  | python3 -c 'import json,sys; d=json.load(sys.stdin); print(d[0]["id"] if d else "")')"
if [[ -z "${notif_cid}" ]]; then
  echo "Client svc-notification not found in realm ${KEYCLOAK_REALM}" >&2
  exit 1
fi

scope_id="$(kcadm get client-scopes -r "${KEYCLOAK_REALM}" --fields id,name \
  | python3 -c 'import json,sys; d=json.load(sys.stdin); print(next((s["id"] for s in d if s.get("name")=="call-scheduling"), ""))')"
if [[ -z "${scope_id}" ]]; then
  echo "Client scope call-scheduling not found in realm ${KEYCLOAK_REALM}" >&2
  exit 1
fi

# The service account user comes from the realm import. Without it the role step below cannot run.
user_id="$(kcadm get users -r "${KEYCLOAK_REALM}" -q username=service-account-svc-notification --fields id \
  | python3 -c 'import json,sys; d=json.load(sys.stdin); print(d[0]["id"] if d else "")')"
if [[ -z "${user_id}" ]]; then
  echo "User service-account-svc-notification not found in realm ${KEYCLOAK_REALM}; re-check the realm import" >&2
  exit 1
fi

has_scope="$(kcadm get "clients/${notif_cid}/optional-client-scopes" -r "${KEYCLOAK_REALM}" --fields name \
  | python3 -c 'import json,sys; print("yes" if any(s.get("name")=="call-scheduling" for s in json.load(sys.stdin)) else "no")')"
if [[ "${has_scope}" == "yes" ]]; then
  echo "[ok] svc-notification already has optional client scope call-scheduling"
elif [[ "${DRY_RUN}" == "true" ]]; then
  echo "[dry-run] would attach optional client scope call-scheduling (${scope_id}) to svc-notification (${notif_cid})"
else
  kcadm update "clients/${notif_cid}/optional-client-scopes/${scope_id}" -r "${KEYCLOAK_REALM}"
  echo "[applied] attached optional client scope call-scheduling to svc-notification"
fi

# 2. Ensure service-account-svc-notification holds realm role internal.scheduling.
has_role="$(kcadm get-roles -r "${KEYCLOAK_REALM}" --uusername service-account-svc-notification --fields name \
  | python3 -c 'import json,sys; print("yes" if any(r.get("name")=="internal.scheduling" for r in json.load(sys.stdin)) else "no")')"
if [[ "${has_role}" == "yes" ]]; then
  echo "[ok] service-account-svc-notification already has realm role internal.scheduling"
elif [[ "${DRY_RUN}" == "true" ]]; then
  echo "[dry-run] would add realm role internal.scheduling to service-account-svc-notification"
else
  kcadm add-roles -r "${KEYCLOAK_REALM}" --uusername service-account-svc-notification --rolename internal.scheduling
  echo "[applied] added realm role internal.scheduling to service-account-svc-notification"
fi

# 3. Ensure single-target policy shp-reject-call-notification-plus-call-scheduling is present.
policies_json="$(kcadm get client-policies/policies -r "${KEYCLOAK_REALM}")"
updated_policies="$(printf '%s' "${policies_json}" | python3 -c '
import json, sys
doc = json.load(sys.stdin)
policies = doc.get("policies", [])
name = "shp-reject-call-notification-plus-call-scheduling"
wanted = {
    "name": name,
    "enabled": True,
    "mode": "STRICT",
    "conditions": [
        {"condition": "grant-type", "configuration": {"grant_types": ["client_credentials"]}},
        {"condition": "client-scopes", "configuration": {"type": "Optional", "scopes": ["call-notification"], "is-negative-logic": False}},
        {"condition": "client-scopes", "configuration": {"type": "Optional", "scopes": ["call-scheduling"], "is-negative-logic": False}},
    ],
    "profiles": ["shp-reject-target-request"],
}
# A policy whose grant-type condition has the wrong key never applies, so the name alone does not prove it is right.
present = next((p for p in policies if p.get("name") == name), None)
if present is not None and all(present.get(k) == v for k, v in wanted.items()):
    print("UNCHANGED")
    sys.exit(0)
doc["policies"] = [p for p in policies if p.get("name") != name] + [wanted]
print(json.dumps(doc))
')"

if [[ "${updated_policies}" == "UNCHANGED" ]]; then
  echo "[ok] client policy shp-reject-call-notification-plus-call-scheduling already present"
elif [[ "${DRY_RUN}" == "true" ]]; then
  echo "[dry-run] would add or correct client policy shp-reject-call-notification-plus-call-scheduling"
else
  printf '%s' "${updated_policies}" | kcadm update client-policies/policies -r "${KEYCLOAK_REALM}" -f -
  echo "[applied] added or corrected client policy shp-reject-call-notification-plus-call-scheduling"
fi
