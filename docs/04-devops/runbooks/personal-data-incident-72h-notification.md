# Template: 72-hour personal-data breach notification (NFR-SEC21)

Status: **Draft template, not submitted.** Use with [personal-data-incident.md](personal-data-incident.md).
Legal basis, the form, the portal, the language and the required fields are **to be confirmed by legal counsel**. The
repository cites only the 72-hour duty (Article 23(1), Law 91/2025/QH15, as cited in TC-NFR-SEC21). Nothing here has
been sent to any authority. This project uses synthetic data only; the placeholders below are for a real incident and must not be filled with patient data in this repository.

> Fill this in **outside** the repository (restricted evidence store). Use counts and categories, never names, national
> IDs, contact details or clinical values. Use internal reference IDs only.

## Clock

| Item | Value |
|---|---|
| Detection time (UTC+7), as recorded in the decision record | `[dd/mm/yyyy hh:mm]` |
| Deadline (detection + 72 hours; counsel to confirm the trigger) | `[dd/mm/yyyy hh:mm]` |
| Time this notice was sent | `[dd/mm/yyyy hh:mm]` |
| If sent after the deadline: reason for the delay | `[text]` |

## 1. Controller and contact

| Field | Value |
|---|---|
| Organisation (legal name, as counsel confirms) | `[to be confirmed]` |
| Data protection contact (role: DPO) | `[role; contact details held outside the repository]` |
| Incident lead (role) | `platform-owner` |
| Reference number of this notice | `SEC21-YYYY-NNN` |

## 2. Nature of the breach

| Field | Value |
|---|---|
| What happened (plain facts, no speculation) | `[text]` |
| How it was discovered (source from §2 of the runbook) | `[text]` |
| Date and time the breach started (or the best estimate, marked as an estimate) | `[text]` |
| Date and time it was contained | `[text]` |
| Still ongoing? | `[yes / no]` |
| Systems and services involved (names from the threat model, e.g. `ai`, `clinical`) | `[list]` |
| Cause, if known | `[text; "under investigation" is acceptable]` |

## 3. Data involved

| Category | Yes / no / unknown | Approximate count of records | Notes (no content) |
|---|---|---|---|
| Identifiers (name, national ID, insurance card, record ID) | `[ ]` | `[ ]` | |
| Contact data (phone, e-mail, address) | `[ ]` | `[ ]` | |
| Health data (clinical record, diagnosis, medication, lab, document) | `[ ]` | `[ ]` | |
| Appointment and scheduling data | `[ ]` | `[ ]` | |
| Account and credential data (tokens, passwords, keys) | `[ ]` | `[ ]` | |
| Other (describe) | `[ ]` | `[ ]` | |

## 4. Data subjects

| Field | Value |
|---|---|
| Number of data subjects affected (approximate, with the basis of the count) | `[ ]` |
| Categories (e.g. patients, clinicians, staff) | `[ ]` |
| Any children or other vulnerable groups affected | `[yes / no / unknown]` |

## 5. Likely consequences

| Field | Value |
|---|---|
| Consequences for the data subjects, in plain terms | `[text]` |
| Severity judged by the DPO (see runbook §3) | `[S1 / S2 / S3]` |

## 6. Measures taken and planned

| Field | Value |
|---|---|
| Containment done (runbook §5.2), with times | `[list]` |
| Measures to reduce the effect on data subjects | `[text]` |
| Measures to prevent recurrence (link the threat-model row and the task) | `[list]` |

## 7. Communication to data subjects

| Field | Value |
|---|---|
| Decided to notify data subjects? (DPO decision) | `[yes / no / later]` |
| If yes: date, channel and wording reference | `[text; channel to be confirmed by counsel]` |
| If no: reason recorded in the decision record | `[ref]` |

## 8. Cross-border element

| Field | Value |
|---|---|
| Was data sent to an external provider (LLM, push, e-mail) during the incident? | `[yes / no / unknown]` |
| Provider and country or region, if known (see the transfer assessment) | `[text]` |

## 9. Attachments kept outside the repository

- [ ] Decision record (runbook §6)
- [ ] Timeline with times in UTC+7
- [ ] Evidence list (runbook §5.3), with hashes where available
- [ ] Notice to the data subjects, if sent

## 10. Sign-off

| Role | Name held outside the repository | Date and time | Signature or approval method |
|---|---|---|---|
| DPO | | | |
| Incident lead (`platform-owner`) | | | |

*This template is not a legal document. Counsel reviews the final text before any submission.*
