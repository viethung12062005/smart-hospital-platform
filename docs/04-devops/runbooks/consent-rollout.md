# AI-Processing Consent Rollout Runbook (AC-CS.1)

This runbook covers the deployment prerequisites, rollout order, live Keycloak update, and synthetic
demo consent seeding for AI-processing consent (`C32`–`C34`, `E13`).

## 1. Prerequisites (`shp-gitops`, Keycloak, NetworkPolicy)

- **Keycloak realm (`identity/realm/services.json`)**: `ml.calls` now includes `"clinical"`, granting
  `svc-ml` the optional scope `call-clinical`, realm role `internal.clinical` on
  `service-account-svc-ml`, and the single-target client policy
  `shp-reject-call-clinical-plus-call-scheduling`.
  - **Fresh clusters / `shp-gitops`**: copy the regenerated `identity/realm/dist/realm-shp-prod.json`
    (AKS) or `identity/realm/dist/realm-shp-oci.json` (OCI k3d) into
    `shp-gitops/platform/charts/shp-keycloak/files/realm-shp.json` and verify with
    `python3 -I tools/identity/realm.py --check --gitops ../shp-gitops`.
  - **Existing live realms** (`--import-realm` skips existing realms): apply the idempotent script
    through `kubectl port-forward` (never expose `/idp/admin` publicly):
    ```bash
    KEYCLOAK_SERVER=http://localhost:8080/idp \
    KEYCLOAK_ADMIN_USER=admin \
    KEYCLOAK_ADMIN_PASSWORD="$KEYCLOAK_ADMIN_PASSWORD" \
    bash tools/identity/grant-ml-clinical.sh --dry-run

    KEYCLOAK_SERVER=http://localhost:8080/idp \
    KEYCLOAK_ADMIN_USER=admin \
    KEYCLOAK_ADMIN_PASSWORD="$KEYCLOAK_ADMIN_PASSWORD" \
    bash tools/identity/grant-ml-clinical.sh
    ```
    The admin token is kept in a temporary file next to `kcadm.sh` and removed on exit, also with
    `--dry-run`. Set `KCADM_CONFIG_DIR` if `/tmp` is not writable there.
  - **Undo on a live realm**: undo only the changes that the script reported as `[applied]`. Keep this
    order: the policy guards the scope, so it goes last. If the script corrected a policy that already
    existed, leave the policy in place. Without the scope or the role, `ml` fails closed (no no-show
    scoring).
    The parentheses run the commands in a subshell: it stops at the first error and always removes the
    admin token, also when pasted into an interactive shell. Leave out the steps that do not apply.
    ```bash
    (
      set -euo pipefail
      CFG_DIR="$(mktemp -d)"
      trap 'rm -rf "$CFG_DIR"' EXIT
      CFG="$CFG_DIR/kcadm.config"  # must not exist yet: kcadm cannot parse an empty file
      KC_CLI_PASSWORD="$KEYCLOAK_ADMIN_PASSWORD" kcadm.sh config credentials --config "$CFG" \
        --server http://localhost:8080/idp --realm master --user admin
      ML_ID="$(kcadm.sh get clients -r shp -q clientId=svc-ml --fields id --config "$CFG" \
        | python3 -c 'import json,sys; print(json.load(sys.stdin)[0]["id"])')"
      SCOPE_ID="$(kcadm.sh get client-scopes -r shp --fields id,name --config "$CFG" \
        | python3 -c 'import json,sys; print(next(s["id"] for s in json.load(sys.stdin) if s["name"] == "call-clinical"))')"

      # 1. Detach the optional scope call-clinical from svc-ml.
      kcadm.sh delete "clients/$ML_ID/optional-client-scopes/$SCOPE_ID" -r shp --config "$CFG"
      # 2. Remove the realm role internal.clinical from the svc-ml service account.
      kcadm.sh remove-roles -r shp --uusername service-account-svc-ml --rolename internal.clinical --config "$CFG"
      # 3. Drop the client policy and keep all others.
      POLICIES="$(kcadm.sh get client-policies/policies -r shp --config "$CFG" \
        | python3 -c 'import json,sys; d=json.load(sys.stdin); d["policies"]=[p for p in d["policies"] if p["name"] != "shp-reject-call-clinical-plus-call-scheduling"]; print(json.dumps(d))')"
      printf '%s' "$POLICIES" | kcadm.sh update client-policies/policies -r shp -f - --config "$CFG"
    )
    ```
- **NetworkPolicy**: No new NetworkPolicy rule is needed. Both `shp-gitops/envs/services-common.yaml`
  and `shp-gitops/envs/oci/ml/values.yaml` already allow same-namespace `podSelector: {}` ingress and
  egress (`ml` -> `clinical` in `shp-apps`) and egress to `shp-iam` port `8080` (Keycloak token
  endpoint).
- **Environment variables for `ml`**: `ml` reads `CLINICAL_URL` with fallback to `SHP_CLINICAL_URL`
  (already set to `http://clinical` in `shp-gitops/envs/services-common.yaml`), `OIDC_TOKEN_ENDPOINT`
  / `TOKEN_ENDPOINT` (already set in `envs/oci/services.yaml`), and `OIDC_CLIENT_SECRET` /
  `CLIENT_SECRET` (already mounted from `shp-oidc-clients` key `svc-ml` in `envs/oci/ml/values.yaml`)
  or `OIDC_CLIENT_ASSERTION_FILE` / `CLIENT_ASSERTION_FILE` (AKS federated JWT).

## 2. Rollout Order and Compatibility

Deploy in this exact order:

1. **Keycloak**: run `tools/identity/grant-ml-clinical.sh` on any existing live realm (and sync
   `realm-shp.json` in `shp-gitops`).
2. **`clinical`**: roll out `services/clinical` so `C32`, `C33`, `C34`
   (`/internal/v1/patients/{id}/consents/check`), `clinical.consents` indexes, and `E13` outbox
   events are live.
3. **`ml`**: roll out `services/ml` BEFORE anyone can grant consent. The new version binds the `ml`
   queue to `shp.clinical.consent-changed.v1` (E13) at startup; an E13 event published before that
   never reaches `ml.patient_consents`, and the training export leaves that patient out.
4. **`web` + synthetic demo consent seeding** (seeding in non-prod / demo environments only): roll
   out `web` (Privacy page) and run `tools/synthetic/seed_consent.py` BEFORE `ai` enforces consent.
5. **`ai`**: roll out `services/ai` to enforce fail-closed C34 consent checks.

The training export is an allowlist (`aiProcessing: true` in `ml.patient_consents`). Right after the
rollout few or no patients have consented, so a retrain request ends without a new candidate and
`production` stays unchanged. Compare the number of patients whose latest `clinical.consents` version
is `granted` with `ml.patient_consents.countDocuments({aiProcessing: true})`; they must be equal.

### Backfill When the Two Counts Differ

E13 events published before the `ml` queue was bound are lost, and running `seed_consent.py` again
does not publish them again. With the new `ml` running, project the latest consent version of each
patient from `clinical.consents` into `ml.patient_consents`. The tool needs `pymongo`, reads the
connection strings from the environment and prints counts only:

```bash
export CLINICAL_MONGODB_URI=...   # read access to the clinical database
export ML_MONGODB_URI=...         # write access to the ml database

python3 -m tools.synthetic.backfill_consent_projection           # dry run, writes nothing
python3 -m tools.synthetic.backfill_consent_projection --apply
```

It never overwrites the same or a newer version, so it is safe to run again and while `ml` consumes
events. After `--apply`, `latest version granted in clinical` and `aiProcessing true in ml now` must
be equal. If they still differ, wait until the `ml` queue is empty and run the dry run again.

### Out-of-Order Compatibility (if `ai` or `ml` deploys before `clinical` or Keycloak)

Both `ai` and `ml` **fail closed** and emit explicit warning logs and Prometheus metrics so an
out-of-order rollout never fails silently:

- **`ai`**:
  - Returns `503 dependency-unavailable` (summary/extraction) and writes an audit event with
    `outcome="error", reason="consent-check-unavailable"`.
  - Logs a `WARNING` on `shp.ai.consent` explicitly naming HTTP `404` (`clinical may be deployed
    without C34`), HTTP `401`/`403` (`verify Keycloak svc-ai call-clinical scope and
    internal.clinical role`), or transport/token failure.
  - Increments `shp_ai_consent_check_total{outcome="unavailable"}` and
    `shp_ai_consent_check_errors_total{reason="endpoint_not_found"|"unauthorized"|"http_status"|"transport"|"invalid_payload"}`.
- **`ml`**:
  - Skips no-show scoring without dropping appointment facts, writes an audit event with
    `outcome="error", reason="consent-unavailable"`, and increments
    `shp_ml_scoring_skipped_total{reason="consent-unavailable"}`.
  - Logs a `WARNING` on `shp.ml.consent` (and on `shp.ml` at startup if `CLINICAL_URL` /
    `SHP_CLINICAL_URL` is unset) explicitly naming `404`, `401`/`403`, or transport/config errors.
  - Increments `shp_ml_consent_check_total{outcome="unavailable"}` and
    `shp_ml_consent_check_errors_total{reason="unconfigured"|"endpoint_not_found"|"unauthorized"|"http_status"|"transport"|"invalid_payload"}`.

## 3. Demo Data: Synthetic Consent Seeding

Run `tools/synthetic/seed_consent.py` **after `clinical` and the new `ml` are live and before `ai`
switches to enforcement**, on demo/local environments only:

```bash
python3 -m tools.synthetic.seed_consent \
  --base-url https://<demo-host> \
  --manifest /path/to/synthetic-demo-consents.json \
  --dry-run

python3 -m tools.synthetic.seed_consent \
  --base-url https://<demo-host> \
  --manifest /path/to/synthetic-demo-consents.json
```

Manifest format (tokens come from environment variables, never stored in the manifest):

```json
{
  "syntheticSeed": true,
  "termsVersion": "synthetic-seed-v1",
  "patients": [
    { "patientId": "<synthetic-patient-1-uuid>", "tokenEnv": "SHP_DEMO_PATIENT_1_TOKEN", "grant": true },
    { "patientId": "<synthetic-patient-2-uuid>", "tokenEnv": "SHP_DEMO_PATIENT_2_TOKEN", "grant": false }
  ]
}
```

Guarantees:
- **Synthetic demo patients only**: the script never queries or enumerates patients from MongoDB or
  the API; other patients never receive silent consent.
- **Visibly marked**: `termsVersion` must start with `synthetic-seed-`, which is stored on the
  immutable `clinical.consents` version 1 record and published in `E13`.
- **Real audit & event**: calls `C33` (`POST /api/v1/clinical/patients/{id}/consents`) with
  `If-Match: W/"0"`, producing the `Consent:update` audit record and `shp.clinical.consent-changed.v1`.
- **At least one synthetic patient without consent**: the script refuses any manifest that does not
  include at least one `grant: false` synthetic patient.
- **Idempotent**: re-running skips any patient that already has consent version >= 1.
