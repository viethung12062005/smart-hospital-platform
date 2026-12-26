# Cross-border transfer impact assessment (TIA) — draft

> **Status: DRAFT, UNSIGNED, NOT SUBMITTED.** Prepared 2026-12-23 from the repository state on branch
> `ENABLER-sec21-privacy-docs`. Not approved by the DPO, the Solution Architect or legal counsel. Required by
> TC-NFR-SEC21 before real data is used (the test case cites Article 20 of Law 91/2025/QH15 on cloud regions outside
> Vietnam and foreign LLM providers; **to be confirmed by legal counsel**). Threat-model gap G9 points here.
>
> **Synthetic data only.** No real personal data is sent to any provider today (NFR-SEC9). This draft describes the
> transfers as **configured in the code and the design** so that counsel can judge them before real data is used. It does not say a transfer is safe.

Read with the [DPIA draft](dpia-draft.md) (risks R-1, R-7, R-12) and the [incident runbook](../../04-devops/runbooks/personal-data-incident.md).

Legend: **config** = a value in the code or a default; **design** = an ADR or design document; **planned** = not built;
**not documented** = the repository does not say. Nothing is marked as verified.

---

## 1. Transfers in scope

| # | Recipient | Endpoint or host (as configured) | Country or region | Status | Evidence |
|---|---|---|---|---|---|
| T1 | DeepSeek API (primary LLM for `rag-answer`, `patient-summary`, `extraction`, `booking-agent`) | `https://api.deepseek.com/v1` (default); allowed hosts list includes `api.deepseek.com` | **Not documented.** The repository does not state where DeepSeek processes or stores requests. | Configured; API key from OCI Vault; no key means the provider is not used | [settings.py](../../../services/ai/src/shp_ai/settings.py) lines 45–48; [llm_config.py](../../../services/ai/src/shp_ai/llm_config.py); [ADR-0013](../adr/0013-llm-deepseek-gemini-local-embedding.md) |
| T2 | Google Gemini API, free tier (fallback for the same tasks) | `https://generativelanguage.googleapis.com/v1beta/openai` (default) | Not documented for the free tier. Google's location is not stated in the repository. | Configured as fallback | settings.py lines 47–48; ADR-0013 |
| T3 | Firebase Cloud Messaging (push reminders) | `https://fcm.googleapis.com/v1/projects/{project_id}/messages:send` | Not documented | Designed and implemented per ADR-0020; live delivery **not verified** (ADR-0020 status) | [ADR-0020](../adr/0020-fcm-http-v1-without-retries.md) |
| T4 | E-mail for reminders and alerts | OCI Email Delivery (SMTP) for production; a Gmail SMTP adapter exists behind the channel port | OCI Email Delivery region: not documented. Gmail: not documented. | Designed (ADR-0021); channel config per NTF-12 | [ADR-0021](../adr/0021-single-oci-vm-k3s.md); [status.py](../../../tools/plan/status.py) NTF-12 |
| T5 | SMS provider | None: SMS is a fake only | — | **Planned**; provider not chosen | status.py NTF-12 |
| T6 | Hosting: OCI VM, Object Storage, Vault | OCI, one Ampere A1 VM ([ADR-0021](../adr/0021-single-oci-vm-k3s.md)) | **The OCI region is not in this repository.** It is set outside it (`OCI_REGION` in the workflows; the Terraform code in [infra/oci](../../../infra/oci/variables.tf) takes it as the variable `region`). | Designed; not measured | ADR-0021, ADR-0023, ADR-0025; [.github/workflows/oci-deploy.yml](../../../.github/workflows/oci-deploy.yml) |
| T7 | CI and images: GitHub, GHCR | GitHub-hosted | Not documented | Source and images only; no personal data | [threat-model.md](../threat-model.md) DF-13 |
| T8 | Let's Encrypt | Certificate requests | Not documented | Domain name only; no personal data | ADR-0021 |

Not a transfer: Ollama (`bge-m3` embeddings and, in the dev profile only, `qwen2.5`) runs inside the cluster. On OCI it
runs embeddings only ([ADR-0013](../adr/0013-llm-deepseek-gemini-local-embedding.md), Proposed note of 2026-12-08).

**Region strings in test fixtures are not evidence of hosting.** `services/ai/tests/test_blobstore_s3.py` uses
`ap-singapore-1`, and `services/document/README.md` lists `us-east-1` as the signing-region default. Neither is the
deployed region, and neither is cited here as one.

---

## 2. What is sent to the LLM providers (T1, T2)

### 2.1 Path

1. `ai` builds the prompt from the user's question, the retrieved knowledge-base chunks and, for the record tasks, record facts from `clinical` (the caller's token is exchanged, RFC 8693, [keycloak.md](../../04-devops/keycloak.md) section 8).
2. The router ([router.py](../../../libs/python/shp_platform/llm/router.py)) redacts the messages before a step that is an external provider sends them. Its module docstring states that providers outside Azure always receive redacted text, even if the configuration says `redact_pii: false`.
3. The provider answers; placeholders are restored **inside the service's memory** only. The reverse map is not logged or stored (module docstring of [pii.py](../../../libs/python/shp_platform/pii.py)).
4. Every call writes an `ai-query` audit record with model, tokens and cost, **not** the question content (DF-07-T6).

The default configuration ([llm_config.py](../../../services/ai/src/shp_ai/llm_config.py)) sets `redactPii` to true for the DeepSeek and Gemini steps. The Ollama step in `rag-answer` is the only step with `redactPii: False`, and it is in-cluster.

### 2.2 Masked by pattern (no name needed)

From `_PATTERNS` in [pii.py](../../../libs/python/shp_platform/pii.py):

| Kind | Pattern (summary) | Example token |
|---|---|---|
| E-mail address | `name@domain` | `[EMAIL_1]` |
| UUID (record ID) | standard UUID form | `[ID_1]` in `redact()`; **kept** in tool-call arguments (`redact_json`) so the model can read IDs back |
| Health-insurance card | two letters + 13 digits; the synthetic `TEST` + 11 digits | `[INSURANCE_1]` |
| National ID (CCCD 12 digits, CMND 9 digits, and the grouped forms) | see the module | `[NATIONAL_ID_1]` |
| Vietnamese phone number | `0…` or `+84…` with separators | `[PHONE_1]` |
| Date (`dd/mm/yyyy`, `dd-mm-yyyy`, `yyyy-mm-dd`) | | `[DATE_1]` |

### 2.3 Masked only when the caller passes the value (`known_pii`)

Names and addresses cannot be matched by pattern. The router masks **PERSON** and other kinds only for the values the
caller passes in `known_pii` (`{"PERSON": [...], "ADDRESS": [...]}`). Matching is per name, in any Vietnamese spelling
([pii.py](../../../libs/python/shp_platform/pii.py) `Redactor`). **Whether each production caller passes the patient's
name and address was not verified in this draft**; the search for callers did not return a production call site.
Until verified, treat names and addresses as **not masked**.

### 2.4 NOT masked (sent as written)

| Item | Why it is not masked | Evidence |
|---|---|---|
| Patient names, relatives' names, doctors' names, when the caller did not pass them | Pattern matching cannot find names | pii.py module docstring: "Known limits, sent unmasked" |
| Part of a passed name (a title or a shortened form of a full name the caller passed) | Only whole names are matched | same |
| Names written in OCR text without a label | Same | same |
| In assistant questions and passages: a given name alone, a lower-case name, a name without a common family name | The unlabelled full-name rule is a heuristic (AIP-14) | [fullnames.py](../../../services/ai/src/shp_ai/extraction/fullnames.py), 12-api-ai §2 |
| Postal address, street name and ward, when not passed | Not in the patterns | pii.py |
| Clinical values: blood pressure, temperature, weight, dosage, diagnoses, medication names, lab results, allergies, free clinical notes | **Deliberately kept**: over-redaction hides the clinical content | [test_pii_synthetic.py](../../../libs/python/tests/test_pii_synthetic.py) line 59; `test_medical_numbers_are_not_redacted` in `test_pii_llm.py` |
| Age, sex, occupation, employer, free-text location, nicknames | Not in the patterns | design; pii.py |
| Knowledge-base document text, incl. any personal data written in a document | Retrieved chunks are sent as messages; redaction applies to what the patterns or the known values match | DF-07 |
| The clinical content of a record that is not a pattern (a free-text sentence about a patient) | Same as above | — |
| Question text the user typed, incl. any personal data they typed | Same | — |
| Tool-call arguments: record IDs (UUIDs) | Kept on purpose | `redact_json` |

**Conclusion of §2.4:** redaction removes identifiers of the listed kinds and the names that are passed. It does not
make the content anonymous. Health content reaches the provider in the clear by design.

---

## 3. Transfer mechanism and safeguards

| Safeguard | Repository position | Status |
|---|---|---|
| Contract or data processing agreement with each provider | **Not in the repository** | `[to be confirmed by legal counsel]`; owner to obtain |
| Standard contractual clauses or equivalent | Not documented | `[to be confirmed by legal counsel]` |
| Provider data use: training on inputs, retention | Gemini free tier: "data may be used to improve the product" (ADR-0013). DeepSeek: not documented. | Open. Gemini free tier must not receive real data (ADR-0013 already limits it to fallback, redacted text, synthetic data). |
| Technical measures | Redaction (§2); only `ai` has egress (NetworkPolicy design, threat-model DF-07); egress allowlist `allowed_llm_hosts`; per-model circuit breaker and daily token budget; no keys in code (OCI Vault, ADR-0025) | design + config; not verified on the VM |
| Organisational measures | Synthetic-only rule (NFR-SEC9); DPO review of break-glass; AI processing consent (C32–C34) | design |
| Minimisation before transfer | §2.2–2.4 | design |
| Choice of provider on residency | Cost is the stated reason to use DeepSeek and Gemini (ADR-0013); residency is not considered in the ADR, except that "data is sent only after PII redaction" | Open |
| Alternatives considered | Azure OpenAI, Claude and Azure Document Intelligence were rejected for cost (ADR-0013); a DeepSeek deployment on Azure AI Foundry was rejected as more costly | design |

---

## 4. Transfers to OCI hosting

| Item | Position | Status |
|---|---|---|
| Data stored outside Vietnam | Possible. The OCI region is not in this repository. | `[to be confirmed: region of the OCI tenancy]` |
| Data stored in Vietnam | Not stated in the repository | Open |
| Backups | Age-encrypted; stored on the VM and in an Object Storage bucket (threat-model §1.3) | Region open (same as above) |
| Keys | OCI Vault (ADR-0025); keys stay in Vault, delivered to the cluster as Kubernetes Secrets | design |
| Access from outside Vietnam | Not stated. Administrators' access is by SSH from `admin_cidrs` and by the OCI Bastion (oci-runbook) | Open |

---

## 5. Risks of the transfers

| ID | Risk | Likelihood / impact (owner's judgement, not measured) | Controls (see §2–3) | Residual |
|---|---|---|---|---|
| X-1 | Health content goes to a provider the patient did not agree to | M / H | AI consent check (design); synthetic only today | High until counsel confirms the consent wording |
| X-2 | A name or address not passed as a known value reaches the provider | H / M | Pattern redaction; known values | High: depends on the callers (§2.3, not verified) |
| X-3 | The provider keeps or trains on the data | M / H | Gemini limited to fallback and synthetic data | High for DeepSeek and Gemini: no agreement in the repository |
| X-4 | The provider is unreachable or changes terms, so the fallback leaks more | L / M | Fallback chain; the last resort does not call an LLM (retrieval-only) | Medium |
| X-5 | Provider location is outside what the law allows | Unknown | None in the repository | `[to be confirmed by legal counsel]` |
| X-6 | Push content reveals a visit to a device owner or to Google | M / M | Minimal push content (threat-model DF-08) | Medium; content not verified |
| X-7 | OCI region outside Vietnam without a documented decision | Unknown | None in the repository | Open |
| X-8 | Provider API key leaked | L / H | OCI Vault; keys not in code (NFR-SEC4) | Medium |

---

## 6. Open items before real data (gaps)

1. Obtain and file the agreement with DeepSeek, Gemini, Google (FCM, and Gmail if used) and Oracle (OCI); record their terms on data use and location.
2. Record the OCI region and the location of backups. Decide whether data may leave Vietnam and on what basis (`[to be confirmed by legal counsel]`).
3. Verify that every production call that sends a patient record passes the patient's known names and address as `known_pii`; add a test that proves it, linked in `automation.yaml`.
4. Decide whether a provider in another country is allowed for the clinical tasks, or whether only self-hosted models are used for them (ADR-0013 already says: "during the defense, state: the real system only sends redacted text, or uses self-hosted models").
5. Decide the SMS provider and its location (NTF-12, planned).
6. Decide on minimal push content and test it (DF-08).
7. Record the provider data-use settings in writing (training opt-out, retention) for each provider, or stop using a provider for real data.

---

## 7. Conclusion and approvals

**Conclusion: not yet possible.** Two transfers (DeepSeek, Gemini) send health content, redacted only for identifiers
the patterns or the known values cover. The repository contains no agreement, no provider location, and no evidence that
names are passed in every call. **Real personal data must not be sent to any provider** until §6 is closed and this
assessment is approved.

| Role | Name held outside the repository | Date | Decision |
|---|---|---|---|
| DPO | | | |
| Solution Architect | | | |
| Legal counsel | | | `[to be confirmed by legal counsel]` |
| Repository owner | | | |

*This draft is unsigned. Nothing in it has been submitted to any authority or provider.*
