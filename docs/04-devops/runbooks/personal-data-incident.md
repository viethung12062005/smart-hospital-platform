# Runbook: personal-data incident (NFR-SEC21)

Owner: repository owner (incident lead), with the DPO and the Solution Architect. Severity: critical.
Status: **Draft, not approved.** Last reviewed: 2026-12-23. **No drill has been held.** The steps in §7 are a
table-top script only; nothing in this runbook has been exercised on a running cluster or with a real person.

This runbook is for a suspected or confirmed breach of personal data (PII or PHI) on the platform. It is not an alert
page: the alerts that point here are listed in §2. For the statutory content of the notice, use the template in
[personal-data-incident-72h-notification.md](personal-data-incident-72h-notification.md). For the assessments that
must exist before real data is used, see [docs/03-architecture/impact-assessments/](../../03-architecture/impact-assessments/README.md).

> **Synthetic data only.** Every environment today holds synthetic data (NFR-SEC9, [00-synthetic-data.md](../../00-synthetic-data.md)).
> This runbook is written for the day real data is used. Treat any drill or real-looking record as a rehearsal, and
> never copy patient data into issues, chat, a PR or this runbook (rules 1 and 2 of [AGENTS.md](../../../AGENTS.md)).

## 1. Why this runbook exists

NFR-SEC21 (SRS source, [60-nfr.yaml](../../02-requirements/srs/content/60-nfr.yaml)) and the test case
TC-NFR-SEC21 ([nfr.yaml](../../06-testing/catalog/nfr.yaml), `level: review`, P0) require:

- breach notification to the competent authority within 72 hours of discovery (the test case cites Article 23(1) of Law 91/2025/QH15);
- a data processing impact assessment and a cross-border transfer impact assessment before real data is used.

The threat model lists the nearest risk as DF-07-T1 (PII/PHI sent to an external LLM without redaction, see
[threat-model.md](../../03-architecture/threat-model.md) §3, DF-07) and the open gap as G9.

**Legal wording is not confirmed here.** Every article number in this runbook is as cited by the repository and must be
checked by legal counsel before it is relied on. Counsel's name and contact belong in the owner's private notes, not in this repository.

## 2. Detection sources that exist today

| Source | What it shows | Where it is defined | Limits |
|---|---|---|---|
| Prometheus alerts routed by Alertmanager to email (OCI Email Delivery) | Service failure, backup, certificate, reminder timeliness, break-glass grant | [oci-observability.md](../oci-observability.md) §7; runbooks in this folder (`Shp*.md`) | No alert is written for "data was exposed". A dead VM stops Alertmanager, which is why the external probe exists ([VMDown.md](VMDown.md)). |
| Break-glass grant alert | A doctor got 60-minute emergency read access to one patient | [break-glass-review.md](break-glass-review.md) (alert `ShpBreakGlassGranted`); the DPO alert within 5 minutes is described in [demo-script-and-defense.md](../../05-plan/demo-script-and-defense.md) | The alert rule file is not in this repository's worktree; its location was not verified in this review. |
| Break-glass review queue | Pending break-glass sessions for DPO review | `GET /api/v1/audit/break-glass` (A5, [11-api-notification-audit-ml.md](../../03-architecture/detailed-design/11-api-notification-audit-ml.md)) | Human review only; a session is not a breach finding by itself. |
| Audit trail | Who read or changed what; hash chain; `audit-verify` detects a broken chain | [threat-model.md](../../03-architecture/threat-model.md) DF-10; [security.yaml](../../06-testing/catalog/security.yaml) line 55 | The chain proves tampering, not disclosure. The newest batches may be altered before the locked copy (ADR-0023). |
| Log and telemetry scans | No PII in logs (CI tests, NFR-SEC13) | [oci-observability.md](../oci-observability.md); [threat-model.md](../../03-architecture/threat-model.md) DF-12-T1 | Runs in CI on synthetic values; it is not a production monitor. Telemetry is kept 3 days (DF-12-T4). |
| Keycloak event log | Logins, failures, admin actions | [keycloak.md](../keycloak.md); threat-model G6 | Where the events are kept and for how long is **not specified** (gap G6). |

**Not in place today (gaps):** no channel for a patient, a clinician or a member of the public to report a suspected
breach; no defined vendor-notice route for the LLM or push providers; no data-loss-prevention or egress monitoring;
no privacy alert rule. These are open items for the owner (§9).

## 3. Severity

Proposed classes. The owner and the DPO confirm the class in the decision record (§6).

| Class | Meaning | Examples |
|---|---|---|
| S1 (critical) | Identifiable health or contact data was, or is likely to have been, read, sent or published by someone not entitled to it, or sent to an external provider without the redaction the design requires | Unredacted patient text reached DeepSeek or Gemini; a bucket with documents became public; an account of a non-care doctor read many patients |
| S2 (major) | A control failed, data may have been exposed, but the evidence points to no real disclosure | Break-glass grant with no valid reason; a backup copy readable by an unintended account; a log line with a name |
| S3 (minor) | A near miss or a test-only finding with synthetic values | A redaction test failed on a synthetic name; a misconfigured non-production environment |

Any doubt starts at S1 and is lowered in the decision record, never the other way round without the DPO.

## 4. Roles

Role names only. Put the named person in the owner's private contact list, not in this repository.

| Role | Duty |
|---|---|
| Incident lead (`platform-owner`, the repository owner) | Declares the incident, runs the clock, approves containment and the decision record |
| DPO | Decides whether the 72-hour notice is due and what goes to data subjects; receives the break-glass queue |
| Solution Architect | Judges the technical scope; owns the redaction and LLM chain |
| DevOps operator | Runs containment on the cluster and the VM; keeps evidence |
| Legal counsel (external, to be named) | Confirms the legal basis, the notice content and the data-subject wording (§8) |
| Scribe | Keeps the timeline in the restricted evidence store, not in the issue tracker |

## 5. First hour

Work in this order. Write each time in UTC+7 in the timeline.

1. **Declare.** Record the time of detection (the clock starts here, §5.1). Open a restricted note; do not open a public issue.
2. **Stop the spread.** Do containment in §5.2 that fits the facts. Do not wait for the full picture.
3. **Preserve evidence.** Do §5.3 before any restart, rebuild or log rotation.
4. **Classify** (§3) and tell the DPO. The DPO decides on the notice.
5. **Decide the scope.** Which data classes, which patients (by internal ID, not by name), which period.
6. **Start the decision record** (§6).

### 5.1 The 72-hour clock

The clock starts at **detection**, as the owner has defined it. It is the time the incident lead first has a reason to
believe personal data was exposed, not the time the root cause is known. The repository cites "discovery" as the trigger
in the test case; counsel must confirm which word the law uses (§8). Until counsel confirms, treat the earlier of the
two as the start.

Record the detection time, the source (§2) and the person who recorded it. A late notice needs a written reason in the decision record.

### 5.2 Containment (switches that exist)

Use the smallest step that stops the exposure. Each step is logged with time and actor.

| Need | Switch that exists | Notes |
|---|---|---|
| Stop the application services (scales the Deployments in the application namespace to 0; Keycloak, databases and the ingress keep running). It also pauses the Argo CD controller, so nothing is synced until the apps are started again | GitHub Actions workflow `oci-ops`, action `stop-apps` | Owner-only (the workflow refuses other actors). Run with `dry_run: true` first. Environment `oci`. Source: [.github/workflows/oci-ops.yml](../../../.github/workflows/oci-ops.yml). |
| Stop the whole cluster | `oci-ops`, action `stop-cluster` | Takes a backup first unless `skip_backup` is set. Do not set `skip_backup` unless the backup itself is the risk. Stopping may destroy evidence held only in the cluster: copy it first. |
| Block one user (clinician, admin, DPO) | `PUT /api/v1/admin/users/{subject}` with `If-Match: W/"<version>"` and `{"disabled": true}`; read `<version>` from `GET /api/v1/admin/users` first (C21, [09-api-clinical.md](../../03-architecture/detailed-design/09-api-clinical.md)) | The break-glass runbook states that active tokens are blocked within 60 seconds. There is no revoke call for a break-glass session; it ends after 60 minutes. |
| Stop an external LLM provider | Remove its API key from the Kubernetes Secret delivered by External Secrets Operator (the router drops a provider with no key from every chain, [llm_config.py](../../../services/ai/src/shp_ai/llm_config.py)); or set a ConfigMap chain without it through `llm_config_path` | Fallback then goes to the task's final fallback (retrieval-only, structured timeline, human review, booking form). The secret change is made in `shp-gitops`, not in this repository. |
| Limit AI call volume | Daily token budget and per-model circuit breaker in the shared router ([router.py](../../../libs/python/shp_platform/llm/router.py)) | Lowers exposure; it does not stop a call that is already sent. |
| Rotate a credential | OCI Vault plus External Secrets Operator ([ADR-0025](../../03-architecture/adr/0025-secrets-and-keys-oci-vault.md)) | The rotation procedure is in `shp-gitops` (`docs/secrets-rotation-oci.md`, cited by the `ShpBackupStale` runbook). It was **not verified** in this worktree. |
| Stop an email or push channel | No switch is documented in this repository | Record this as a gap in the decision record; stop the workload (above) instead. |

Do not use a NetworkPolicy change as containment unless it has been tested on the VM first: the design relies on
NetworkPolicy, and a wrong rule breaks every flow.

### 5.3 Evidence to keep

Store it in a restricted location agreed by the owner and the DPO. Never in the repository, an issue or a chat.

- Timeline with UTC+7 times and the actor of each action.
- The alert or the report that started the incident, unedited.
- Audit records covering the scope (A5 items, the audit export), with their hash-chain check result from `audit-verify`.
- Container image digests and Git SHAs of the running services; the LLM chain configuration in force at the time.
- Keycloak event-log extract for the scope (copy it now: its retention is not specified, gap G6).
- Telemetry extracts that matter (retention is about 3 days, DF-12-T4).
- Screenshots or exports only after the DPO has agreed the handling; they may contain personal data.

## 6. Decision record

Fill in one record per decision. Keep it with the evidence.

| Field | Value |
|---|---|
| Incident ID | `SEC21-YYYY-NNN` |
| Detection time (UTC+7) and source | |
| Class (§3) and reason | |
| What data classes were involved (§ of the DPIA) | |
| Number of data subjects, by count only | |
| Scope period | |
| Containment done (§5.2), with times | |
| Notice to the competent authority: due time, decision, reason if late | |
| Notice to data subjects: decision, channel, reason | |
| Who decided (roles) and when | |
| Open questions for counsel | |

## 7. Table-top drill (not yet held)

Purpose: rehearse §5 and §6 on paper with the roles in §4. Use only synthetic values. The drill is complete when every
row of the record form (§7.3) is filled and the owner has signed it. **No drill has been held.**

### 7.1 Script

Run it in 60 minutes. The facilitator reads one inject at a time and waits for the team's answer before the next.

| Minute | Inject (synthetic) | Expected team action |
|---|---|---|
| 0 | A synthetic patient's note, with a synthetic name, appears in an external LLM provider's request log that the platform team can see. | Declare; start the clock; name the class; ask the SA which step sent it. |
| 5 | The SA says the note went through the `rag-answer` chain to the first external step. | Decide containment: stop the external provider (§5.2) and the `ai` workload if needed. Preserve evidence first. |
| 15 | The DPO asks for the list of affected synthetic patients. | Scribe pulls the scope from the audit trail, by internal ID. No names in the chat. |
| 25 | A second inject: a break-glass session with no reason, granted 40 minutes ago. | Use the break-glass runbook; decide whether the case is part of the incident. |
| 35 | The team must decide whether the 72-hour notice is due. | DPO records the decision; if "not due", record the reason. |
| 45 | Counsel asks what the data subjects were told. | Team points to the communication decision (§8) and confirms the channel. |
| 55 | Facilitator asks for the closing actions. | Write the closing review items (§9) with an owner and a date. |

### 7.2 Measures to record

- Time from the first inject to the declaration (target: the team states one; the value is recorded, not judged).
- Time from detection to the decision on the notice.
- Containment steps that were used, and any that were missing.
- Any step that needed a switch the repository does not document.

### 7.3 Record form

| Field | Value |
|---|---|
| Drill ID | |
| Date and time (UTC+7) | |
| Facilitator (role) | |
| Participants (roles) | |
| Injects completed (minutes) | |
| Time to declaration | |
| Time to notice decision | |
| Containment steps used | |
| Steps that were missing or unclear | |
| Document changes needed (list) | |
| Owner sign-off (role and date) | |

## 8. Notice to data subjects and to the authority

- **Authority:** use [the 72-hour template](personal-data-incident-72h-notification.md). The repository cites the 72-hour
  duty only (Article 23(1), Law 91/2025/QH15, as cited in TC-NFR-SEC21). The content, the portal and the format are
  **to be confirmed by legal counsel**.
- **Data subjects:** the repository holds contact data only in the `clinical` service ([threat-model.md](../../03-architecture/threat-model.md) §1.3).
  The channel, timing and wording of a notice to data subjects are **not defined** in this repository and **to be
  confirmed by legal counsel**. The DPO owns the decision.
- **Vendors (LLM, push, email):** no notice route is defined; record any vendor contact in the decision record.

## 9. Closing review

Within the period the owner sets (proposed: 10 working days after closure), the incident lead writes a short review:

1. Root cause and the control that should have stopped it (cite the threat-model row and the test).
2. Which tests were missing, and the task that will add them (a test is linked in `automation.yaml` when it is added).
3. Whether the threat model, the DPIA ([dpia-draft.md](../../03-architecture/impact-assessments/dpia-draft.md)) or the TIA changes.
4. Whether any gap in the threat-model §6 list is now closed or needs a new row.

Keep the review free of patient data. Link it from the decision record.

## 10. Open questions for the owner

1. Who receives a privacy report from outside the team, and through which channel?
2. Where is the alert rule for `ShpBreakGlassGranted` and is there a privacy-specific alert rule?
3. Which switch stops the email and push channel? (None is documented.)
4. Where is the rotation procedure for the LLM keys, and has it been run?
5. Who is the legal counsel, and what is the process to reach them within 72 hours?
6. Is the drill to be held before real data is used? (Yes, proposed.)
