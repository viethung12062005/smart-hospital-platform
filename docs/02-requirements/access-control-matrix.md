# Phase 2 - Access control matrix

> The assignment requires demonstrating an "access-control matrix in action". Each cell of the table is an automated test
> (NFR-SEC2). Combines RBAC (by role) with ABAC (by relationship to the patient).

**Legend:** Yes = allowed, No = not allowed, **Own** = own data only,
**Care** = only patients with a treatment relationship (an appointment/encounter with the doctor within 12 months or a future appointment),
**BG** = allowed via break-glass (UC-10), **Rel** = only documents already released to the patient.

| Resource / Action | Patient | Doctor | Nurse | Admin | DPO |
|---|---|---|---|---|---|
| Patient: read | Own | Care / BG | Yes | No | No |
| Patient profiles: list own, add a dependent | Yes | No | No | No | No |
| Patient timeline (C19) | No | Care / BG | Yes | No | No |
| Patient: reveal national ID number | No | No | Yes | No | No |
| Record claim with an OTP (request, verify) | Yes | No | No | No | No |
| Link an adult relative with an OTP (request, confirm) | Yes | No | No | No | No |
| Patient: create / update | Own (administrative information) | No | Yes | No | No |
| Patient: merge duplicate records | No | No | Yes | No | No |
| Patient: search (name, year of birth) | No | Yes | Yes | No | No |
| Schedule / Slot: view free slots | Yes | Yes | Yes | Yes | No |
| Schedule / Slot: create / update / block | No | No | Yes | Yes | No |
| Appointment: book | Own | No | Yes | No | No |
| Appointment: cancel | Own (>= 2h before the visit) | No | Yes | No | No |
| Appointment: reschedule | Own (>= 2h before the visit) | No | Yes | No | No |
| Appointment: view | Own | The doctor's own | Yes | No | No |
| Appointment: view version history (`GET /fhir/Appointment/{id}/_history`) | No | No | Yes | Yes | No |
| Appointment: check-in | No | No | Yes | No | No |
| Encounter / Observation: read | Own (finished) | Care / BG | Yes | No | No |
| Encounter: create / check-in | No | Care | Yes | No | No |
| Condition (diagnosis): write | No | Care | No | No | No |
| Observation (vital signs): write | No | Care | Yes | No | No |
| Document: upload | No | Care | Yes | No | No |
| Document: download | Own + Rel | Care / BG | Yes | No | No |
| Document: release to patient | No | Care | No | No | No |
| RAG assistant: ask | No | Yes | Yes | No | No |
| Knowledge base: manage documents | No | No | No | Yes | No |
| AI record summary | No | Care / BG | No | No | No |
| Approve AI extraction results | No | Care | Yes | No | No |
| Booking chatbot | Own | No | No | No | No |
| Users / roles: manage | No | No | No | Yes | No |
| Audit: view / export reports | No | No | No | Yes (no access to clinical content) | Yes |
| Audit: filter events by patient (`Audit/read-patient`) | No | No | No | No | Yes |
| Audit: review break-glass sessions (`Audit:review`) | No | No | No | No | Yes |
| Audit: modify / delete | No | No | No | No | No |
| Break-glass | No | Yes (reason required, 60 minutes) | No | No | No |
| Break-glass: list own live sessions | No | Own | No | No | No |
| Backup / restore | No | No | No | Yes (via operations pipeline, with approval) | No |

> **Admin and appointment history (SCH-21):** Admin reads an appointment's **version history** through
> `GET /fhir/Appointment/{id}/_history` (`AppointmentHistory`, non-clinical) but has no direct `Appointment` read:
> `Appointment` stays clinical data. Rules `APPT-HIST-NUR` and `APPT-HIST-ADM` in `contracts/authz/matrix.yaml`.

## Enforcement rules
1. **Default deny**: an action not present in the table is denied.
2. Permissions are checked in the **service that owns the data**; the gateway only validates the token and does not decide permissions.
3. A denial returns `403` and **is also written to the audit log** (permission-probing detection).
4. AI (RAG, summary, chatbot) calls other services **using the user's token** (on-behalf-of), so it never has broader permissions than the user.
5. Service-to-service uses workload identity and may call only declared endpoints.
