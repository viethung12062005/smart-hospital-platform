# Impact assessments (NFR-SEC21)

Status of this folder: **drafts, unsigned, not submitted.** Prepared 2026-12-23 for TC-NFR-SEC21 (`level: review`, P0).
Nothing here is approved, and no requirement or test is marked as passed by these documents.

The platform holds **synthetic data only** today (NFR-SEC9). These assessments describe the processing and the transfers
as designed and configured, so that the DPO, the Solution Architect and legal counsel can decide before any real data is used.

| Document | Purpose | Status |
|---|---|---|
| [dpia-draft.md](dpia-draft.md) | Data processing impact assessment: data categories, purposes, legal basis, retention, recipients, risks, controls, gaps | Draft, unsigned |
| [cross-border-transfer-tia-draft.md](cross-border-transfer-tia-draft.md) | Transfer impact assessment for the configured LLM, push and e-mail providers and for hosting outside Vietnam; what is and is not masked | Draft, unsigned |
| [../../04-devops/runbooks/personal-data-incident.md](../../04-devops/runbooks/personal-data-incident.md) | Incident runbook, 72-hour clock, table-top drill script (not yet held) | Draft, not approved |
| [../../04-devops/runbooks/personal-data-incident-72h-notification.md](../../04-devops/runbooks/personal-data-incident-72h-notification.md) | Fill-in template for the notice to the competent authority | Draft template |

## Rules for these documents

- Legal statements cite only the repository. Every article not cited there is marked `[to be confirmed by legal counsel]`.
- Technical statements cite a path in this repository, or are marked as planned or not documented.
- No real names, e-mail addresses or contact details appear. Roles are used instead; the named persons are held outside the repository.
- Update a draft when the processing, a provider or a control changes. The threat model (§7) lists the triggers.

## Before real data is used

All of these must be true, and the owner records each one in the DPIA §10 and the TIA §7:

1. Both drafts are reviewed and approved by the DPO and the Solution Architect, and legal counsel has confirmed the legal wording.
2. Each provider agreement is on file, with its data-use and location terms (TIA §3, §6).
3. The incident drill is held and its record is filed (runbook §7).
4. The open gaps in the threat model §6 that touch these assessments are closed or explicitly accepted.
5. A third-party penetration test has run (threat-model G8).
