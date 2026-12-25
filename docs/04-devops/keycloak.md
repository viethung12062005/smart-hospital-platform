# Keycloak operations (IAM-01)

Decision: [ADR-0017](../03-architecture/adr/0017-keycloak-identity-everywhere.md). Cluster state: `platform/charts/shp-keycloak` in `shp-gitops`.
Azure side (PostgreSQL, workload identity, Key Vault secrets): module `keycloak-infra` in `shp-infra` (IAC-16).

## 1. What runs where

| Item | Local (`dev/`, kind `shp-local`) | uat / prod (AKS, Argo CD) |
|---|---|---|
| Image | `localhost/shp-keycloak:dev`: Keycloak 26.8.4 plus the SHP provider JAR, built by `make up` from `identity/keycloak/Dockerfile` (IAM-03) | `quay.io/keycloak/keycloak:26.8.2`, pinned by digest in the chart; moves to the SHP image with the follow-up of section 11 |
| Namespace | `shp-deps` | `shp-iam` (PSA restricted, default-deny NetworkPolicy) |
| Replicas | 1, `start-dev`, H2 | uat 1, prod 2 (`envs/prod/keycloak.yaml`), `start`, clustering over DNS_PING (`keycloak-headless`) |
| Database | embedded | dedicated PostgreSQL Flexible Server of IAC-16 (not shared with scheduling) |
| Public address | `http://localhost:18080/realms/shp` | `https://<gateway.hostname>/idp/realms/shp` through the shared Envoy Gateway |
| Realm | `dev/chart/shp-local-deps/files/realm-shp.json` | `platform/charts/shp-keycloak/files/realm-shp.json` |
| Users | fake users from `make seed-users` | none in git; staff are invited by an admin, patients self-register (IAM-03/08) |
| Mail (forgot password) | Mailpit in `shp-deps` (`mailpit:1025`), nothing leaves the machine | SMTP relay from `${SHP_SMTP_*}` placeholders (section 11) |
| Secrets | random, in `dev/.local/` | Key Vault `keycloak-db-password`, `keycloak-admin-password` through the Secrets Store CSI driver |

Version pin: Keycloak 26.8.4 is the version the SHP image, the local chart and the container tests run; the chart in
`shp-gitops` still pins the stock 26.8.2 image and moves with the switch to the SHP image (section 1, OCI cluster image). Kubernetes
service-account client authentication (IAM-02) and standard token exchange v2 (IAM-07) are enabled by default there; they do
not exist in 26.0, which the local chart used before IAM-01.

### OCI cluster image (ADR-0021, ADR-0026)

`identity/keycloak/Dockerfile` has a second target, `optimized`: the same image with `kc.sh build` already run for
PostgreSQL, so a pod starts with `start --optimized`. The default target is unchanged and still serves local development.
The `image-arm64` job of `.github/workflows/img-keycloak.yml` builds it on an arm64 runner, starts it on PostgreSQL with a
memory limit of 896 MiB, imports the prod realm (`tools/identity/smoke-optimized.sh`) and scans it.

Published and wired for OCI: the arm64 image is published and signed as `ghcr.io/viethung12062005/shp-keycloak` (CIT-14),
and the chart in `shp-gitops` also runs on OCI k3d through `envs/oci/keycloak.yaml` (`start --optimized`, in-cluster
database `postgresql-keycloak` in namespace `data`, `ExternalSecret` from OCI Vault). The Azure values (stock image,
Key Vault) remain for the AKS environments. Not done yet: nothing of this is applied on a cluster, so the OCI chart path
is untested at runtime; check the `SHP_SMTP_*` variables of section 11, the absence of `externalTrafficPolicy` on the
ClusterIP Service (the API server rejects it) and the memory limit of 896 MiB (oci-k3d-runtime.md section 5). Behind the
k3d load balancer all clients may arrive with one source address, which would
turn the per-address rate limit of `/idp` into a shared one: measure it before real use.

## 2. Realm as code: one source, two outputs

```
identity/realm/base.json           everything every environment shares (roles, clients, token lifetimes, policies)
identity/realm/overlay-local.json  local only: localhost redirect URIs, the dev client shp-test, sslRequired=none
identity/realm/overlay-prod.json   cluster: redirect URI https://${SHP_PUBLIC_HOST}/*
        |  python3 -I tools/identity/realm.py
        v
dev/chart/shp-local-deps/files/realm-shp.json      local realm (generated, committed)
identity/realm/dist/realm-shp-prod.json            cluster realm (generated, committed) -> copied to shp-gitops
```

- Never edit a generated file. Edit `base.json` or an overlay, run the generator, commit the three changes together.
- `python3 -I tools/identity/realm.py --check` (CI job `identity`) fails when a generated file drifts. The check also fails
  when the cluster realm contains `users`, `credentials`, a literal password/secret/value, `localhost` or `shp-test`.
- `python3 -m pytest tools/identity` tests the merge and that local and cluster realms differ only in redirect URIs.
- Secret-like values are `${PLACEHOLDER}`s that Keycloak replaces from the pod environment at import. In `shp-gitops` the
  copy is checked by `tools/validate.sh` (`APP_DIR=<this repo>` also compares it with the generated file).
- Realm behaviour is proven against a real Keycloak: `KeycloakRealmAsCodeTest` (cluster realm, imported with the same
  environment variable the chart sets) and `KeycloakTokenTest` (local realm), both in `libs/java/shp-security`.

### Changing the realm in a running environment
`--import-realm` imports only when the realm does not exist. A new database (every ephemeral environment, ADR-0009) is
therefore rebuilt exactly from code. For an environment whose database already holds the realm, a merged realm change is
**not** applied automatically: apply it with `kcadm.sh` through `kubectl port-forward` or recreate the realm (this deletes its
users, so only in uat before real use). A reconcile job (keycloak-config-cli with a dedicated client in `master`) is the
planned follow-up; it needs an admin service client that does not exist yet.

## 3. Network and the admin console (ADR-0017, IAC-16)

- The `/idp` HTTPRoute (namespace `shp-apps`, attached to the `https` listener) routes only
  `/idp/realms/shp/{protocol/openid-connect,.well-known,login-actions,account}`, `/idp/realms/shp` and `/idp/resources`.
  The admin console and REST API (`/idp/admin`), the master realm, dynamic client registration, health and metrics are not
  routed: a request for them reaches the web app, never Keycloak. The route is the only path control; pods in `shp-apps` can
  still reach `keycloak:8080/idp/admin` directly (section 9).
- NetworkPolicy in `shp-iam`: default-deny both ways; ingress 8080 only from `envoy-gateway-system` (public route) and
  `shp-apps` (token validators fetch the signing keys), 7800 only between Keycloak pods; egress only DNS, the other
  replicas, PostgreSQL (`database.egressCidr`) and HTTPS to public addresses for the service-account JWKS fetch (IAM-02).
- Admin access: `kubectl -n shp-iam port-forward svc/keycloak 8080:8080`, then `http://localhost:8080/idp/admin`. Access is
  controlled by Kubernetes RBAC. A fixed admin IP range can be added with `networkPolicy.adminCidrs` once an internal address exists.

## 4. Database authentication (decision of IAM-01)
Stock Keycloak connects to PostgreSQL with a password; Entra (workload identity) sign-in needs the Azure JDBC authentication
plugin inside the image. Decision: **password mode** (`keycloak_values.database.auth = "password"` in IAC-16): the password is
generated by Terraform, stored only in Key Vault, mounted by the CSI driver and read as `KC_DB_PASSWORD`. Moving to Entra sign-in
is a later change that needs the plugin in the image: `identity/keycloak/Dockerfile` (IAM-03) is the image to add it to.

## 5. Bring-up checklist (uat / prod)
1. IAC-16 applied; `terraform output keycloak_values` copied (non-secret fields) into `shp-gitops` `envs/<env>/keycloak.yaml`.
2. The Keycloak chart sets `SHP_SMTP_HOST`, `SHP_SMTP_PORT`, `SHP_SMTP_FROM`, `SHP_SMTP_USER` and `SHP_SMTP_PASSWORD` (the last from Key Vault): the realm's mail server (section 11).
3. `envs/<env>/services.yaml`: `OIDC_AUTHORITY=https://<gateway.hostname>/idp/realms/shp`, and per service
   `OIDC_AUDIENCE=svc-<service>` for every service that receives service tokens (the gateway keeps `shp-api`; every
   service accepts `shp-api` as well, see section 7).
4. Argo CD syncs the `keycloak` Application (wave -1). First start runs the Quarkus build, then imports the realm (2 to 4 minutes).
5. Log in through `port-forward` with the `admin` account, create a permanent administrator with MFA, then disable the bootstrap account.

## 6. What is not verified on a real cloud
The chart was rendered, validated and run on a private kind cluster with a throwaway PostgreSQL. Not verifiable without Azure:
the Key Vault CSI sync, workload identity, the private endpoint path to the managed PostgreSQL, the Envoy Gateway route and
certificate, and Argo CD sync ordering.

## 7. Service accounts for /internal (IAM-02)

**Decision: the Kubernetes ServiceAccount token, not a rotating secret.** Keycloak 26.8 ships "Signed JWT - Federated" client
authentication with an identity provider of type `kubernetes` as a supported, default-on feature (`client-auth-federated`,
`kubernetes-service-accounts`; verified through `/admin/serverinfo`: neither is listed as preview or disabled). A service pod
mounts a projected token whose audience is the realm issuer; Keycloak verifies it against the cluster's OIDC issuer keys and
finds the client by (issuer, `sub` = `system:serviceaccount:shp-apps:<service>`). Consequences:
- No client secret is stored anywhere (Key Vault, Kubernetes, Argo CD), so the 90-day rotation duty disappears; the kubelet
  rotates the token (about an hour) and the Python client re-reads the file on each request (`shp_platform.client_auth`).
- A pod can only become the client bound to its own ServiceAccount: presenting `scheduling`'s token while asking for `svc-notification` is refused.
- Needs: the cluster OIDC issuer reachable by Keycloak over HTTPS (AKS: `oidc_issuer_url` of IAC; the chart opens egress 443),
  a ServiceAccount per service named after it (already the convention), and a projected-token volume in the service pod.
- The fallback (client secret) stays available: set `serviceClientAuth` to `client-secret` in an overlay. Locally this is the
  mode used: Keycloak generates the secret at import, nothing is stored in git; read it with the admin API.

How it is built: `identity/realm/services.json` lists each caller and the services it may call. The generator creates
the confidential client `svc-<caller>` with roles `internal.<target>` for its `calls` list. The caller sends exactly one
of its optional OAuth scopes, `scope=call-<target>`; that scope maps only `svc-<target>` into the access token.
Keycloak validates the scope assignment, and built-in client policies reject missing or combined target scopes.
These policies use strict matching: if the grant or scope condition cannot evaluate an event, the policy does not
apply. This keeps the policies off unrelated flows such as browser authorization-code redemption.
An `audience` parameter does not select a target for client credentials. In the cluster realm the identity provider
`kubernetes` takes its issuer from `${SHP_K8S_OIDC_ISSUER}` (chart value `kubernetesClientAuth.issuer`).

**Audience is an isolation boundary (ADR-0017).**

| Access token | `aud` | Accepted by |
|---|---|---|
| Interactive (`shp-web`; `shp-test` is local only) | `shp-api` only | every service |
| Workload (client credentials, `svc-<caller>`) | one selected `svc-<target>` | that target only |
| Delegated (exchange-only client `shp-api`) | one selected `svc-<target>` | that target only |

A service sets `OIDC_AUDIENCE=svc-<name>` and its validator accepts that value or `shp-api` (Java
`ShpJwt.acceptedAudiences`, Python `AuthSettings.accepted_audiences`). Java and Python cache workload tokens
separately by target. Do not reuse a target-bound interceptor or token for another service.

The endpoint side: `require_service(<target>, "svc-<caller>")` (Python `Authenticator.require_service`, Java
`ShpJwt.requireService`) checks `azp` against the allow-list and requires the role `internal.<target>`. Use the guard on
every `/internal` endpoint; the gateway additionally never routes `/internal/**` from outside.

Callers today, straight from `services.json`: `scheduling`, `notification`, `document`, `ai`, `ml` and `audit` call `clinical`
(identity lookup, 09 section 4; AI-processing consent check C34 for `ai` and `ml`); `clinical` calls `document`, `scheduling`
and `notification`; `ml` calls `scheduling` and `clinical`; `ai` may also exchange a user token for `clinical` and `scheduling`.
A service that resolves identities or checks consent must be a caller in `services.json`; otherwise its token request is refused
and every request it serves fails (SHR-32 added `audit`; privacy consent rollout added `ml` -> `clinical`, applied to an existing
live realm via the idempotent script `tools/identity/grant-ml-clinical.sh`).

What a Java service sets to use its client (`ServiceTokenInterceptor`, library `shp-web`; the Helm values live in
`shp-platform-templates` and `shp-gitops`): `OIDC_CLIENT_SECRET` from a Secret (`secretEnv`) in the secret mode, or
`OIDC_CLIENT_ASSERTION_FILE` (path of the projected ServiceAccount token) in the cluster mode; `OIDC_TOKEN_ENDPOINT` and
`OIDC_CLIENT_ID` (`svc-<service>`) only when they cannot be derived from `OIDC_JWK_SET_URI` / `OIDC_AUTHORITY` and the
application name.

The OTP endpoints of `notification` require `internal.notification`, the same convention as every other target
(detailed-design 11 was aligned in IAM-10).

Tested against Keycloak 26.8.4 in containers: `KeycloakServiceAccountTest` (roles and audiences per service, a service token
refused by another service and by the `shp-api` audience, wrong secret, no password grant, the token carries no user role)
and `KeycloakFederatedClientAuthTest` (cluster realm; a container plays the cluster's OIDC issuer; right ServiceAccount
accepted; another ServiceAccount, wrong audience, expired token, foreign key and a client secret all refused).
`ShpJwtTest` covers the audience rule and the guard without a container; `libs/python/tests/test_security.py` proves the
same behaviour for the Python library.

Not done here: the `microservice` chart (shp-platform-templates) has no projected-token volume, and services do not yet set
`CLIENT_ASSERTION_FILE`; until then a service can only use the secret fallback. Follow-up: add `serviceAccountToken` volume
support to the chart and set the audience to the realm issuer.

## 8. Token exchange for the ai service (IAM-07)

**Variant: standard token exchange v2** (feature `token-exchange-standard:v2`, enabled by default in Keycloak 26.8; `/admin/serverinfo`
lists the legacy `token-exchange` v1 and `token-exchange-delegation` as preview and disabled, so they are not used). Source: Keycloak
documentation "Configuring and using token exchange", section "Standard token exchange" (https://www.keycloak.org/securing-apps/token-exchange),
which states that V2 is "fully supported", V1 is a deprecated preview, that the requesting client must be confidential and have
the "Standard token exchange" switch on, that the subject token must name the requesting client in its audience, that `audience`
must be a client id, and how `audience` filters the `aud` claim.

How it is configured (`identity/realm/services.json`, generated into both realms):

- Only the confidential `shp-api` client enables standard exchange. It has no service account, browser or password grant.
  Keycloak's existing requester-audience check succeeds because `shp-api` is already the sole interactive access-token
  audience. There is no `svc-ai` audience mapper on either web client. Workload client `svc-ai` cannot exchange.
- AI requests `scope=exchange-<target>` and RFC 8693 `audience=svc-<target>`. The exchange-only client has optional
  scopes for its `exchange` list only. Keycloak rejects an absent or combined target selection, a mismatched audience,
  or a target not granted for exchange, even if AI is allowed to call it via client credentials.
- The returned access token keeps the user's `sub`, roles and `amr` (including MFA), is capped by the subject token's
  lifetime, and has `azp=shp-api` and only the selected target audience. It has no `internal.*` role. Standard v2
  does not add `act`: audit can identify AI's dedicated requester by `azp=shp-api`. A revoked or disabled user cannot
  obtain another exchange, but an existing token remains valid until expiry. Keycloak also supports an explicit OIDC
  ID-token response; that is not an access token, and Java/Python reject Keycloak ID tokens even with `aud=shp-api`.

Provisioning is separate from the workload client's: set AI's `EXCHANGE_CLIENT_SECRET` locally via the secret
injection path, or `EXCHANGE_CLIENT_ASSERTION_FILE` in the cluster. The assertion must be issued for
`system:serviceaccount:shp-apps:ai-exchange` with the realm issuer audience. Keycloak resolves federated clients by issuer
and subject, so the ordinary AI pod's `ai` ServiceAccount token cannot authenticate as `shp-api`; do not reuse the
ordinary AI credential or grant broad token-minting permissions. Provisioning and rotation of the separate assertion
through a dedicated identity are rollout prerequisites; this repository does not provision it. Apply the new client,
client scopes and client policies together and remove the obsolete direct audience mappers from existing realms
(section 2). Previously issued access tokens are unaffected until they expire or are revoked.

`KeycloakTokenExchangeTest` uses a real browser authorization-code flow and live token endpoint. It also checks
target isolation, MFA retention, disabled exchange, other clients, tampering, the workload-only destination and
missing/combined targets. `KeycloakFederatedClientAuthTest` exercises the cluster realm with an isolated test issuer.

## 9. Hardening (IAM-06)

Realm settings (`identity/realm/base.json`, both environments), each proven in `KeycloakHardeningTest` on Keycloak 26.8.4:

| Control | Setting | Notes |
|---|---|---|
| Password hashing | `hashAlgorithm(argon2)`: Argon2id v1.3, Keycloak defaults (m=7168 KiB, t=5, p=1) | Asserted from the stored credential (`type=id`). |
| Password policy | `length(12)`, `maxLength(128)`, `notUsername`, `notEmail`, `passwordBlacklist(breached-passwords.txt)`; no composition rules, no expiry | NIST SP 800-63B-4 as in ADR-0017. `notUsername` rejects only a password that is exactly the username (tested); Keycloak 26.8 also has `notContainsUsername` (rejects a password that contains it), which is not enabled because it would reject legitimate passphrases for short usernames. |
| Breached list | `identity/realm/breached-passwords.txt`, mounted into Keycloak's `data/password-blacklists/` | Starter list of 45 entries. Replace it with a large breached-password list before real users register. |
| Lockout | `bruteForceProtected`, 5 failures, temporary (60 s growing to 15 min), never permanent | Per account. An unrelated account keeps working. |
| Events | login, failures, password and OTP changes, lockouts kept 90 days; admin events on, without details (no password in them) | Feeds IAM-05. |

Differences from ADR-0017 (stock Keycloak cannot do them; decisions for the SA):
- **Staff password length 14.** Decided in IAM-10: one policy of 12 characters for everyone (a realm has a single password policy); the staff guarantee is the second factor (section 10).
- **IP-based blocking.** Keycloak locks accounts, not addresses. The public route has a per-client-IP rate limit in Envoy instead
  (`BackendTrafficPolicy`, 120 requests per minute); it counts the real client IP only if the load balancer preserves it
  (`externalTrafficPolicy: Local` or a `ClientTrafficPolicy` that trusts the forwarded header), which is not configured here.
- **Staff MFA**: done in IAM-10 (section 10).

### Admin console not exposed to the Internet
The `/idp` HTTPRoute is the **only** path control from outside: it lists only the OIDC paths (section 3), so `/idp/admin`, the master
realm, client registration, health and metrics answer 404 without reaching Keycloak, and `tools/validate.sh` fails when a rendered route
would expose them. That was exercised through a real Envoy Gateway 1.9.3 on a private kind cluster: `/idp/realms/shp/...` answered 200
and `/idp/admin/...`, `/idp/realms/master`, `/idp/realms/shp/clients-registrations/...`, `/idp/health/ready`, `/idp/metrics` answered 404.

It is not a network boundary. NetworkPolicy lets the Envoy proxy **and every pod in `shp-apps`** reach port 8080 (the services fetch the
signing keys), and NetworkPolicy has no path rules, so any pod in `shp-apps` can call `keycloak:8080/idp/admin` directly. What protects the
admin API there is the admin credential itself: a named administrator account with MFA, no service has one, and the bootstrap account is
disabled (checklist step 5). Human access is `kubectl -n shp-iam port-forward svc/keycloak 8080:8080`, which Kubernetes RBAC controls.
A path-level policy (or a separate management port) that would keep `/idp/admin` away from `shp-apps` is not configured; that is a
follow-up, not a property of the current setup.

### Backups and restore
- **Cloud:** the managed PostgreSQL server of IAC-16 keeps automated backups and point-in-time restore (retention `backup_retention_days`,
  7 by default, geo-redundant in prod); it is a separate server from scheduling so a restore never rolls scheduling back. Restore:
  `az postgres flexible-server restore --source-server <iam-server> --name <new-server> --restore-time <UTC time>`, then point `database.host`
  of `envs/<env>/keycloak.yaml` at the new server (Argo CD rolls the pods). **Not tested on Azure** (nothing is applied there yet); do a drill
  in uat and record the time against the RTO (AC-16.2).
- **Logical, tested locally:** `KeycloakBackupRestoreTest` runs Keycloak on PostgreSQL A, creates a user, dumps A with `pg_dump -Fc`, destroys A,
  restores the dump into an empty PostgreSQL B with `pg_restore`, starts Keycloak B on B with no realm import and no bootstrap admin, and checks that
  the realm settings, the clients, the master-realm administrator, and the user (same `sub`, same password) are all back. Run it with
  `mvn -B -pl libs/java/shp-security -am verify`. The same commands work against the managed server through a private connection:
  `pg_dump -h <fqdn> -U keycloak -Fc keycloak > keycloak.dump` and `pg_restore -h <new-fqdn> -U keycloak -d keycloak --no-owner keycloak.dump`.
- What a backup holds: password hashes (Argon2id) and the realm signing keys. Treat dumps like production secrets (encrypted storage, access limited to the IAM operators).

## 10. Staff MFA and recorded design decisions (IAM-10)

### Recorded decisions (SA)
1. **Staff MFA is TOTP, enforced by the realm and visible in the token.** Patients are not forced. WebAuthn is optional and not enabled.
2. **One password policy for everyone: minimum 12 characters** (`length(12)`). The earlier "14 for staff" in ADR-0017 is withdrawn; staff are protected by the second factor.
3. **Audience.** `aud` is an isolation boundary (IAM-02): a user token carries `shp-api`, a service token carries only the target's `svc-<target>`, and a service accepts its own audience or `shp-api`. Exchanged tokens (IAM-07) name the target only (section 7).
4. **Naming.** The role for the OTP endpoints of `notification` is `internal.notification` (the code and realm convention), not `internal.otp`.

### How staff MFA is built (supported mechanism, no script, no custom code)
Researched on Keycloak 26.8.2 (the stock flows are unchanged in 26.8.4) through `/admin/serverinfo` and by experiment: the protocol mapper `oidc-amr-mapper` (*Authentication Method Reference (AMR)*) exists and is supported. It
emits the reference values configured on the authentication steps that ran: an authenticator execution carries `default.reference.value` (and a max age) in its config, and the mapper writes those
values into `amr`. Without that config the claim is an empty list. So the realm sets reference value `mfa` on the OTP step and adds the mapper to `shp-web` (and the local `shp-test`, and `svc-ai` for exchanged tokens).
- `identity/realm/flows.json` holds the complete authentication flows of Keycloak 26.8.2 (unchanged in 26.8.4; a realm import that names any flow replaces the defaults) with these changes, merged by `tools/identity/realm.py` **into the cluster realm only**: the local realm keeps the stock flows (decision N3), because a developer's seeded staff user must sign in with a password on their own machine. `SHP_REQUIRE_MFA_FOR_STAFF` is the one switch both libraries read (the local chart sets `false`). The flows are:
  a conditional sub-flow **Browser - Staff MFA** in `forms` (condition: holds role `mfa-required`; step: OTP form REQUIRED, reference `mfa`). An OTP form step with no enrolled factor makes
  Keycloak start the *Configure OTP* required action, so staff without a factor are forced to enrol. The stock conditional OTP sub-flow now skips staff (they were just asked) and applies to patients who chose to enrol OTP.
  The same pair exists in the direct-grant flow (the `shp-test` client; the local realm has neither, and the MFA test creates a test-only client so it can run against the cluster realm).
- Staff roles `doctor`, `nurse`, `admin`, `dpo` are composites that include the marker role `mfa-required`, so a user with any staff role (even next to `patient`) is caught by one condition.
  The marker appears in the `roles` claim and is ignored by `ShpJwt` (it keeps only SHP roles).
- `ShpJwt`, shp-web and the Python library are **unchanged**: they already demand `amr` containing `mfa` for staff.
- Upgrading Keycloak: `flows.json` pins the stock flows of 26.8.2. The stock flows did not change in 26.8.3 or 26.8.4: a partial export of a
  fresh realm from each stock image (26.8.2, 26.8.3, 26.8.4), compared without the generated UUIDs, is identical, so `flows.json` was kept
  as it is. On a future upgrade repeat that comparison; if the stock flows differ, regenerate from a partial export
  (`/admin/realms/shp/partial-export`) and re-apply the edits (`Browser - Staff MFA`, `Direct Grant - Staff MFA`, the patient exclusion,
  the reference config). The keycloak.v2 login templates that the SHP theme extends changed in 26.8.4 only in `login-oauth-grant.ftl`
  (consent form field `code` renamed `session_code`, not overridden by SHP), `resources/css/styles.css` (social provider button layout,
  QR code size) and two `kcContentWrapperClass`/`kcMarginTopClass` values in `theme.properties` (responsive margins), which the SHP theme
  inherits; the SHP pages use `template.ftl`, `field.ftl` and `buttons.ftl`, which did not change.
- 26.8.x upgrade notes checked for this realm (`docs/upgrading` of 26.8.2 to 26.8.4, partly read): the realm has no client policies, so the
  26.8.4 changes to mandatory PKCE, the secure redirect URI enforcer and the auth-flow enforcer do not apply; Hibernate second-level and
  query caches are off by default from 26.8.4 (performance only, no data change); the 26.8.2 DCR policy migration means a rolling upgrade
  is not supported, so the cluster is stopped and upgraded together. Rollback: 26.8.3 started again on a dev-file (H2) data volume that 26.8.4 had started on; PostgreSQL (uat, prod) was not tested, so a rollback there is not proven.

### What is proven (real Keycloak 26.8.4 in a container; `KeycloakStaffMfaTest`, `KeycloakTokenTest`, `KeycloakTokenExchangeTest`, `KeycloakHardeningTest`)
- Each staff role: password alone gets no token; password plus a valid TOTP code gets a token with `amr` containing `mfa` that `ShpJwt` accepts as staff; a wrong code is refused.
- A staff user with no factor cannot get a token by direct grant, and in the browser flow is sent to *Configure OTP* after the password page.
- A patient signs in with the password only (no OTP page) and passes `ShpJwt` with the MFA rule on; a patient who enrolled OTP is asked for it.
- The exchanged token of a staff user keeps `amr` containing `mfa` and names only `svc-clinical`; internal service tokens name only their targets (`svc-<target>`).
- A password of 11 characters is refused, 12 accepted.

### What is not proven or is limited
- **First login:** the token issued in the same login that enrols the first TOTP has no `amr: mfa` (the factor was created in that session, not presented), so `ShpJwt` refuses it as a staff token; the user signs in again and is asked for the code. The web app must tell the user to sign in again after enrolling.
- Only TOTP is covered; WebAuthn is not configured. Recovery codes and loss of the authenticator are not designed here (an admin resets the credential).
- The `amr` claim states that an OTP step ran in the session. An existing single-sign-on session keeps its original `amr`; session lifetime is bounded by the realm's session settings.
- Direct grant: the cluster realm has no client with the password grant (`shp-test` is local only), so staff MFA is enforced there only through the browser flow; a test that needs the direct grant creates its own client (`KeycloakTestSupport.createTestClient`). The earlier observation that a staff user without a factor gets a 500 `unknown_error` from the direct grant came from the local realm while it still carried the staff-MFA flows; since decision N3 the local realm is stock and cannot reproduce it.
- Not tested in a browser with a real authenticator app or on the cluster; the realm of a running environment is not changed by a merge (section 2).
- Local dev users made by `make seed-users` hold a staff role but need no second factor: the local realm has no staff-MFA flow (decision N3), and `make token USER=doctor.demo` needs no code. `TOTP=<code> make token ...` still works if you enrol an authenticator locally (the stock conditional OTP applies to any user who has one).

## 11. Login theme and mail (IAM-03)

**What it is.** The `shp` login theme (`identity/keycloak/src/main/resources/theme/shp/login`) extends Keycloak's stock `keycloak.v2`
theme (PatternFly 5). It changes only colours, type and wording: `css/shp.css` maps the SHP design tokens (`web/src/styles/tokens.css`)
onto PatternFly variables, and `messages_vi.properties` / `messages_en.properties` override the keys the hospital words differently.
No page template is copied, so a Keycloak upgrade keeps the stock pages' accessibility and security fixes. The realm sets
`loginTheme=shp`, `internationalizationEnabled`, `supportedLocales=[vi, en]`, `defaultLocale=vi` and `resetPasswordAllowed`.
Keycloak picks the language from `kc_locale`, its locale cookie, the user's `locale` attribute and the browser's `Accept-Language`,
then the realm default; a browser with no preference gets Vietnamese.

**How it ships.** `identity/keycloak` is a Maven module of the root reactor that builds one provider JAR (`shp-keycloak.jar`).
`identity/keycloak/Dockerfile` copies it into `/opt/keycloak/providers` of Keycloak 26.8.4 (digest `sha256:d6fa62cd…bb165`, the 26.8.4 release image). The OS patch stage that pinned glibc, sqlite, nspr and nss was dropped with 26.8.4: that base already carries the patched versions.
Locally `make up` builds the image, loads it into kind and sets its id as a pod annotation, so a rebuilt image restarts Keycloak.
A realm that names a theme Keycloak does not have falls back to the default theme, so the stock-image tests in `libs/java/shp-security` still run.

**Not revealing accounts.**
- Sign-in: an unknown account, a wrong password and a temporarily locked account show the same text (`invalidUserMessage` =
  `accountTemporarilyDisabledMessage`, pinned in the theme so a Keycloak translation change cannot make them differ).
- Forgot password: Keycloak answers "if the details match an account, you will receive an email" for any input, and mails only an
  existing account. This holds only while mail works: with no working mail server Keycloak answers an existing account with
  "failed to send email" and so reveals it. The realm therefore always has a mail server: Mailpit locally (`overlay-local.json`),
  and in the cluster an authenticated STARTTLS relay from `${SHP_SMTP_HOST}`, `${SHP_SMTP_PORT}`, `${SHP_SMTP_FROM}`, `${SHP_SMTP_USER}`
  and `${SHP_SMTP_PASSWORD}` (`overlay-prod.json`), which the chart must set from Key Vault. Keycloak refuses to import the realm
  when `SHP_SMTP_FROM` is not a valid address, so the `shp-gitops` copy of this realm and those chart variables must change together.

**Proven** (`mvn -B -pl identity/keycloak -am verify`, real Keycloak 26.8.4 and Mailpit in containers, with the JAR the image ships):
`LoginThemeIT` (Vietnamese by default, English for an English browser, the stylesheet is served, the same answer for unknown/wrong/locked,
forgot password answers the same and mails only the existing account, in Vietnamese) and `ThemeContrastTest` (every text/background pair
of `shp.css` is at least 4.5:1, WCAG 2.1 AA). An axe-core scan (WCAG 2.1 A/AA rules) of the sign-in, sign-in error, forgot-password and
"email sent" pages in Vietnamese and English found no violation; it was run by hand against the image, it is not in CI.

**Not done here (follow-up).**
- Cluster: publishing the image to ACR (a CI image job), pointing `platform/charts/shp-keycloak` in `shp-gitops` at it, and setting the
  `SHP_SMTP_*` variables (mail relay and its Key Vault secret in `shp-infra`). Until then uat/prod run the stock image with the default theme.
  Keycloak 26.8.2 bundled `guava` 33.6.0 (CVE-2026-102554, HIGH, fixed in 33.7.2), which the container scan of the platform templates
  blocks. Keycloak 26.8.3 and 26.8.4 bundle `guava` 33.7.2 (checked in the images, `lib/lib/main`); whether the scan now passes is
  not verified here, the CI container scan decides.
- Accounts created with a phone number (IAM-08) have no email; resetting their password by an OTP code belongs to the OTP work (IAM-04, IAM-09).

## 12. Patient sign-up (IAM-08)

The custom `shp registration` flow asks for one Vietnamese mobile number or email address and requires an unchecked Terms of use
checkbox. It then sends a six-digit ownership code through the `shp-otp` provider contract. Only after a valid code does it look
up the identifier: an owner of an existing account is offered sign-in and password reset; a new owner chooses a password and gets
the `patient` role. Phone numbers are normalized to `+84` and stored as the username, which is also what sign-in asks for; email
addresses are stored lower-case. The verified phone/email and the acceptance timestamp are stored on the Keycloak user; passwords
remain only in Keycloak. Vietnamese is the realm default and English remains selectable.

The order is the account-enumeration control: the identifier and invalid-code pages have the same status and visible answer for
existing and new identifiers. No user lookup occurs before ownership verification. Logs and events do not include the identifier
or code.

The realm deliberately keeps `registrationAllowed=false` until IAM-04 supplies the production `shp-otp` provider backed by
notification N8/N9. Enabling registration before that provider is installed would expose a flow that can only fail closed. IAM-08
tests enable it only in a disposable Keycloak container and install a test-only provider JAR; that JAR is built with the Maven test
classifier and is not copied by `identity/keycloak/Dockerfile`.

`SignUpIT` proves the Vietnamese and English pages, required terms, phone and email account creation, verified attributes and the
patient role, signing in with the stored `+84` username, password policy, code error/lock/rate-limit messages, restart with another
identifier, and no account disclosure before a valid ownership code. IAM-04 remains responsible for the real N8/N9 client,
five-minute expiry, single use and Zalo-to-SMS delivery behavior; IAM-09 owns destination/IP rate limits and the development fake
provider.

The realm keeps the stock username-and-password form, so it still works on the stock image (the shp-security tests import it
there). Signing in with a number written in national form (`0901 234 567`) would need a custom form and therefore the SHP image
everywhere; it is left out of IAM-08 and should be decided with the image rollout (IAM-04) if patients need it.

## OTP codes and identity audit (IAM-04, IAM-05, IAM-09)

The provider JAR of `identity/keycloak` is configured with environment variables. Secrets come from the environment
only.

| Variable | Meaning (default) |
|---|---|
| `KC_SPI_SHP_OTP_PROVIDER` | `notification` (default) or `fake` (development and tests only: sends nothing) |
| `KC_SPI_SHP_OTP_NOTIFICATION_BASE_URL` | Base URL of the notification service (N8, N9) |
| `KC_SPI_SHP_OTP_NOTIFICATION_TOKEN_URL` | Token endpoint of the `shp` realm |
| `KC_SPI_SHP_OTP_NOTIFICATION_CLIENT_ID` | Caller client (`svc-keycloak`) |
| `KC_SPI_SHP_OTP_NOTIFICATION_CLIENT_SECRET` | Secret of that client |
| `KC_SPI_SHP_OTP_NOTIFICATION_MAX_PER_DESTINATION`, `..._MAX_PER_IP`, `..._WINDOW_SECONDS` | Code request limits (5, 20, 3600) |
| `KC_SPI_SHP_OTP_FAKE_CODE_DIR` | Fake provider: directory to write codes to (unset: not written) |
| `KC_SPI_EVENTS_LISTENER_SHP_AUDIT_URI` | AMQP URI of RabbitMQ for `audit.recorded`; unset: identity events are not audited |

- Without base URL, token URL and secret, sign-up reports that codes are unavailable.
- The per-IP limit uses the address Keycloak sees, so the proxy headers must be configured behind a proxy.
- A signed-in user changes the phone number or email with `kc_action=shp-change-contact`. N8 has no email-change
  purpose, so both send `change-phone`.
- Keycloak has no outbox: an audit event is lost if RabbitMQ stays unreachable through three attempts or Keycloak
  stops while it is queued. Every loss is logged as an error with the event id.
