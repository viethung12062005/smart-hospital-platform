import type {
  AllergyIntolerance,
  Bundle,
  Condition,
  Encounter,
  Observation,
  Patient,
  Practitioner,
  PractitionerRole,
} from '@medplum/fhirtypes';
import { apiRequest, bundleEntries, etagOf } from './client';
import { cccdValueOf, withCccdIdentifier } from './nationalId';

// Endpoints per docs/03-architecture/detailed-design/09-api-clinical.md (C1, C2, C3, C4, C5, C6, C9, C11, C12, C13, C16, C19, C20, C22-C28, C31).

export type ProfileRelationship = 'self' | 'guardian' | 'proxy';
export type ProfileScope = 'full' | 'booking' | 'records';

export interface LinkedProfileSummary {
  readonly patientId: string;
  readonly relationship: Exclude<ProfileRelationship, 'self'>;
  readonly scope: ProfileScope;
  readonly expiresAt: string | null;
}

export interface ManagedProfile {
  readonly profileId: string;
  readonly patientId: string;
  readonly displayName: string | null;
  readonly relationship: ProfileRelationship;
  readonly scope: ProfileScope;
  readonly status?: 'active' | 'pending' | 'revoked';
  readonly expiresAt: string | null;
}

export interface CreateDependentInput {
  readonly family: string;
  readonly given: string;
  readonly birthDate: string;
  readonly gender: 'male' | 'female' | 'other';
  readonly declaration: boolean;
}

export interface RequestRelativeLinkInput {
  readonly name: string;
  readonly birthDate: string;
  readonly phone?: string;
  readonly email?: string;
  readonly scope: 'booking' | 'records';
}

export interface Me {
  readonly sub: string;
  readonly subject?: string;
  readonly roles: string[];
  /** For example Patient/p-001 or Practitioner/pr-001. */
  readonly fhirUser?: string;
  readonly name?: string;
  readonly linkedProfiles?: LinkedProfileSummary[];
}

/** C2: the current user; the canonical source of fhirUser (used when booking for yourself). */
export async function getMe(): Promise<Me> {
  const { data } = await apiRequest<Me>('/api/v1/me');
  return data;
}

/** C6: the API refuses a name shorter than this, counted in composed letters (AC-SP.1). */
const MIN_SEARCH_LENGTH = 3;

export function canSearchPatients(text: string): boolean {
  return text.normalize('NFC').trim().length >= MIN_SEARCH_LENGTH;
}

/**
 * C6: find patients with POST _search, form-urlencoded (parameters are not in the URL so PII does not leak into logs).
 * An all-digit string is treated as a phone number, a BN-... form as a patient ID, anything else as a name.
 */
export async function searchPatients(text: string): Promise<Patient[]> {
  const q = text.trim();
  const form = new URLSearchParams({ _count: '50' });
  if (/^\+?\d{9,12}$/.test(q)) form.set('phone', q);
  else if (/^BN-/i.test(q)) form.set('identifier', `urn:shp:mrn|${q.toUpperCase()}`);
  else form.set('name', q);
  const { data } = await apiRequest<Bundle>('/fhir/Patient/_search', { method: 'POST', form });
  return bundleEntries<Patient>(data);
}

export interface BreakGlassSession {
  /** End of the read-only emergency session (60 minutes after it started). */
  readonly expiresAt: string;
}

export interface LiveBreakGlassSession {
  readonly patientId: string;
  readonly expiresAt: string;
}

/**
 * C20: a doctor without a care relationship opens a 60-minute read-only emergency session for one patient.
 * `reason` is 20-500 characters; the DPO is notified and every read in the session is audited (ETREAT).
 */
export async function startBreakGlass(patientId: string, reason: string): Promise<BreakGlassSession> {
  const { data } = await apiRequest<BreakGlassSession>('/api/v1/clinical/break-glass', {
    method: 'POST',
    body: { patientId, reason },
  });
  return data;
}

/** C31: the doctor's own live break-glass sessions, soonest expiry first. */
export async function listBreakGlassSessions(): Promise<LiveBreakGlassSession[]> {
  const { data } = await apiRequest<{ items: LiveBreakGlassSession[] }>('/api/v1/clinical/break-glass');
  return data.items;
}

export async function getPatient(
  id: string,
  options?: { readonly signal?: AbortSignal; readonly retry429?: boolean },
): Promise<Patient> {
  const { data } = await apiRequest<Patient>(`/fhir/Patient/${id}`, {
    signal: options?.signal,
    retry429: options?.retry429,
  });
  return data;
}

/** C4 with the version: the ETag is needed as If-Match when the record is edited (C5). */
export async function getPatientWithVersion(id: string): Promise<{ patient: Patient; etag?: string }> {
  const { data, etag } = await apiRequest<Patient>(`/fhir/Patient/${id}`);
  return { patient: data, etag: etag ?? etagOf(data) };
}

/** Administrative fields entered on the registration forms (C1, C3). */
export interface RegistrationInput {
  readonly family: string;
  readonly given: string;
  readonly phone: string;
  readonly email?: string;
  readonly gender: 'male' | 'female' | 'other';
  readonly birthDate: string;
  readonly city?: string;
  readonly district?: string;
  readonly language: 'vi' | 'en';
}

export interface Registration {
  readonly patientId: string;
  readonly mrn: string;
}

/** C1: patient self-registration. 422 duplicate-patient-suspected when phone + date of birth match a record. */
export async function registerSelf(input: RegistrationInput, idempotencyKey: string): Promise<Registration> {
  const { data } = await apiRequest<Registration>('/api/v1/registration', {
    method: 'POST',
    idempotencyKey,
    body: {
      name: { family: input.family.trim(), given: input.given.trim().split(/\s+/).filter(Boolean) },
      phone: input.phone.trim(),
      ...(input.email?.trim() ? { email: input.email.trim() } : {}),
      gender: input.gender,
      birthDate: input.birthDate,
      address: { city: input.city?.trim() ?? '', district: input.district?.trim() ?? '' },
      language: input.language,
    },
  });
  return data;
}

/** Normalize Vietnamese local mobile/landline numbers (0xxxxxxxxx) to strict E.164 (+84xxxxxxxxx) for FHIR Patient.telecom. */
export function toE164Phone(raw: string): string {
  const cleaned = raw.trim().replace(/[\s()-]+/g, '');
  if (/^0\d{8,10}$/.test(cleaned)) {
    return `+84${cleaned.slice(1)}`;
  }
  return cleaned;
}

/**
 * C3: a nurse creates a record for a patient who has no account (same duplicate check as C1). With `overrideReason`
 * the request is sent with `?forceCreate=true` and `X-Duplicate-Override-Reason`, after the nurse has verified in
 * person that a suspected duplicate is a different patient (the override is audited).
 */
export async function createPatientAtDesk(
  input: RegistrationInput,
  idempotencyKey: string,
  overrideReason?: string,
): Promise<Patient> {
  const family = input.family.trim();
  const given = input.given.trim().split(/\s+/).filter(Boolean);
  const fullText = [family, ...given].filter(Boolean).join(' ');
  const email = input.email?.trim();
  const city = input.city?.trim();
  const district = input.district?.trim();
  const patient: Patient = {
    resourceType: 'Patient',
    active: true,
    name: [{ use: 'official', text: fullText, family, given }],
    gender: input.gender,
    birthDate: input.birthDate,
    telecom: [
      { system: 'phone', value: toE164Phone(input.phone) },
      ...(email ? [{ system: 'email' as const, value: email }] : []),
    ],
    ...(city || district
      ? {
          address: [
            {
              ...(city ? { city } : {}),
              ...(district ? { district } : {}),
            },
          ],
        }
      : {}),
    communication: [{ language: { coding: [{ system: 'urn:ietf:bcp:47', code: input.language }] } }],
  };
  const { data } = await apiRequest<Patient>(overrideReason ? '/fhir/Patient?forceCreate=true' : '/fhir/Patient', {
    method: 'POST',
    idempotencyKey,
    body: patient,
    ...(overrideReason ? { headers: { 'X-Duplicate-Override-Reason': overrideReason } } : {}),
  });
  return data;
}

/** C5: edit the administrative fields; `If-Match` carries the version that was read (412 when it is old). */
export async function updatePatient(
  patient: Patient,
  etag: string | undefined,
): Promise<{ patient: Patient; etag?: string }> {
  const normalizedAddresses = (patient.address ?? [])
    .map((a) => ({
      ...(a.text?.trim() ? { text: a.text.trim() } : {}),
      ...(a.city?.trim() ? { city: a.city.trim() } : {}),
      ...(a.district?.trim() ? { district: a.district.trim() } : {}),
    }))
    .filter((a) => Object.keys(a).length > 0);
  const normalized: Patient = {
    ...patient,
    ...(patient.telecom
      ? {
          telecom: patient.telecom.map((t) =>
            t.system === 'phone' && t.value ? { ...t, value: toE164Phone(t.value) } : t,
          ),
        }
      : {}),
    ...(patient.address !== undefined
      ? normalizedAddresses.length > 0
        ? { address: normalizedAddresses }
        : { address: undefined }
      : {}),
  };
  const { data, etag: saved } = await apiRequest<Patient>(`/fhir/Patient/${patient.id}`, {
    method: 'PUT',
    body: normalized,
    ifMatch: etag,
  });
  return { patient: data, etag: saved ?? etagOf(data) };
}

/** C4 (?reveal=national-id): Nurse reveals full CCCD number (audited on backend). */
export async function revealPatientNationalId(id: string): Promise<string | undefined> {
  const { data } = await apiRequest<Patient>(`/fhir/Patient/${id}?reveal=national-id`);
  return cccdValueOf(data);
}

/** C5: Nurse stores/updates the patient's CCCD with consent (and mismatch reason when required). */
export async function savePatientNationalId(
  patient: Patient,
  etag: string | undefined,
  input: { readonly number: string; readonly consent: boolean; readonly reason?: string },
): Promise<{ patient: Patient; etag?: string }> {
  return updatePatient(withCccdIdentifier(patient, input), etag);
}

function nextPageTokenOf(bundle: Bundle | undefined): string | undefined {
  const url = bundle?.link?.find((l) => l.relation === 'next')?.url;
  if (!url) return undefined;
  const query = url.includes('?') ? url.slice(url.indexOf('?') + 1) : url;
  return new URLSearchParams(query).get('_page_token') ?? undefined;
}

/** C9: directory of active practitioners, paginated at _count=100 (07 §4 max). */
export async function searchPractitioners(): Promise<Practitioner[]> {
  const out: Practitioner[] = [];
  let token: string | undefined;
  for (let page = 0; page < 5; page++) {
    const qs = new URLSearchParams({ _count: '100' });
    if (token) qs.set('_page_token', token);
    const { data } = await apiRequest<Bundle>(`/fhir/Practitioner?${qs}`);
    out.push(...bundleEntries<Practitioner>(data));
    token = nextPageTokenOf(data);
    if (!token) break;
  }
  return out;
}

/** C9: directory of active practitioner roles (specialties), paginated at _count=100. */
export async function searchPractitionerRoles(): Promise<PractitionerRole[]> {
  const out: PractitionerRole[] = [];
  let token: string | undefined;
  for (let page = 0; page < 5; page++) {
    const qs = new URLSearchParams({ _count: '100' });
    if (token) qs.set('_page_token', token);
    const { data } = await apiRequest<Bundle>(`/fhir/PractitionerRole?${qs}`);
    out.push(...bundleEntries<PractitionerRole>(data).filter((r) => r.resourceType === 'PractitionerRole'));
    token = nextPageTokenOf(data);
    if (!token) break;
  }
  return out;
}

// ---------- C10, C21: Admin Staff & Account Management ----------

export interface AdminUserAccount {
  readonly subject: string;
  readonly fhirUser: string;
  readonly roles: readonly string[];
  readonly disabled: boolean;
  readonly version: number;
  readonly createdAt?: string;
  readonly updatedAt?: string;
  readonly username?: string | null;
  readonly email?: string | null;
  readonly displayName?: string | null;
  readonly totpConfigured?: boolean;
  readonly requireTotp?: boolean;
  readonly totpRequired?: boolean | null;
}

export interface AdminUserPage {
  readonly items: AdminUserAccount[];
  readonly nextPageToken?: string | null;
}

export interface ProvisionStaffAccountInput {
  readonly fhirUser: string;
  readonly roles: ('doctor' | 'nurse')[];
  readonly username: string;
  readonly email: string;
  readonly password: string;
  readonly firstName: string;
  readonly lastName: string;
  readonly requireTotp?: boolean;
}

/** C21: list linked accounts (Admin only). */
export async function listAdminUsers(count?: number, pageToken?: string): Promise<AdminUserPage> {
  const qs = new URLSearchParams();
  if (count !== undefined) qs.set('_count', String(count));
  if (pageToken) qs.set('_page_token', pageToken);
  const suffix = qs.toString() ? `?${qs.toString()}` : '';
  const { data } = await apiRequest<AdminUserPage>(`/api/v1/admin/users${suffix}`);
  return data;
}

/** C10: create a FHIR Practitioner resource (Admin only). */
export async function createPractitioner(practitioner: Practitioner): Promise<Practitioner> {
  const { data } = await apiRequest<Practitioner>('/fhir/Practitioner', {
    method: 'POST',
    body: practitioner,
  });
  return data;
}

/** C10: create a FHIR PractitionerRole resource (Admin only). */
export async function createPractitionerRole(role: PractitionerRole): Promise<PractitionerRole> {
  const { data } = await apiRequest<PractitionerRole>('/fhir/PractitionerRole', {
    method: 'POST',
    body: role,
  });
  return data;
}

/** C21: provision a new Keycloak staff account + link it to a Practitioner (Admin only). */
export async function provisionStaffAccount(input: ProvisionStaffAccountInput): Promise<AdminUserAccount> {
  const { data } = await apiRequest<AdminUserAccount>('/api/v1/admin/users', {
    method: 'POST',
    body: input,
  });
  return data;
}

/** C21: lock/unlock an account or reset TOTP MFA so next login prompts QR setup (Admin only, If-Match = W/"version"). */
export async function updateAdminUser(
  subject: string,
  body: { readonly disabled?: boolean; readonly resetTotp?: boolean },
  etag: string,
): Promise<AdminUserAccount> {
  const { data } = await apiRequest<AdminUserAccount>(`/api/v1/admin/users/${encodeURIComponent(subject)}`, {
    method: 'PUT',
    body,
    ifMatch: etag,
  });
  return data;
}

/**
 * The clinical service has no `_sort` (09-api-clinical.md): it answers 400. Lists are ordered here, newest first;
 * items without a date go last.
 */
function newestFirst<T>(items: T[], timeOf: (item: T) => string | undefined): T[] {
  const ms = (item: T) => {
    const t = Date.parse(timeOf(item) ?? '');
    return Number.isNaN(t) ? Number.NEGATIVE_INFINITY : t;
  };
  return [...items].sort((a, b) => {
    const x = ms(a);
    const y = ms(b);
    return x === y ? 0 : y > x ? 1 : -1;
  });
}

const encounterTime = (e: Encounter) => e.period?.start;
const observationTime = (o: Observation) => o.effectiveDateTime ?? o.effectivePeriod?.start ?? o.issued;

/**
 * C12: Encounter search requires `patient` and only accepts `patient` + `_count` (1..100);
 * status filtering is applied client-side so the server never returns 400 unsupported-parameter.
 */
export async function searchEncounters(q: { patient?: string; status?: string }): Promise<Encounter[]> {
  if (!q.patient) return [];
  const patientRef = q.patient.startsWith('Patient/') ? q.patient : `Patient/${q.patient}`;
  const qs = new URLSearchParams({ patient: patientRef, _count: '100' });
  const { data } = await apiRequest<Bundle>(`/fhir/Encounter?${qs}`);
  const items = bundleEntries<Encounter>(data);
  const filtered = q.status ? items.filter((e) => e.status === q.status) : items;
  return newestFirst(filtered, encounterTime);
}

export interface PatientSummary {
  readonly conditions: Condition[];
  readonly allergies: AllergyIntolerance[];
  readonly vitals: Observation[];
}

export async function getPatientSummary(patientId: string): Promise<PatientSummary> {
  const p = `patient=Patient/${patientId}`;
  const [c, a, o] = await Promise.all([
    apiRequest<Bundle>(`/fhir/Condition?${p}`),
    apiRequest<Bundle>(`/fhir/AllergyIntolerance?${p}`),
    apiRequest<Bundle>(`/fhir/Observation?${p}&category=vital-signs&_count=20`),
  ]);
  return {
    conditions: bundleEntries<Condition>(c.data),
    allergies: bundleEntries<AllergyIntolerance>(a.data),
    vitals: newestFirst(bundleEntries<Observation>(o.data), observationTime),
  };
}

export const TIMELINE_TYPES = ['encounter', 'observation', 'condition', 'allergy', 'document'] as const;
export type TimelineType = (typeof TIMELINE_TYPES)[number];

export interface TimelineItem {
  readonly time: string;
  readonly type: TimelineType;
  readonly id: string;
  readonly title?: string;
  readonly summary?: string;
  readonly practitioner?: { readonly id: string; readonly display?: string };
  /** For example Encounter/0192...; unique in the timeline. */
  readonly ref: string;
}

export interface TimelinePage {
  readonly items: TimelineItem[];
  readonly nextCursor?: string;
  /** Sources that could not be read for this page, for example ["document"]. */
  readonly partial?: string[];
}

/** C19: the patient's timeline, newest first, keyset paged. No `types` means every type; `from`/`to` are instants. */
export async function getTimeline(
  patientId: string,
  q: {
    readonly types?: readonly TimelineType[];
    readonly from?: string;
    readonly to?: string;
    readonly limit?: number;
    readonly cursor?: string;
  } = {},
): Promise<TimelinePage> {
  const qs = new URLSearchParams();
  if (q.types?.length) qs.set('types', q.types.join(','));
  if (q.from) qs.set('from', q.from);
  if (q.to) qs.set('to', q.to);
  if (q.limit) qs.set('limit', String(q.limit));
  if (q.cursor) qs.set('cursor', q.cursor);
  const { data } = await apiRequest<TimelinePage>(`/api/v1/clinical/patients/${patientId}/timeline?${qs}`);
  return data;
}

/** C12: one Encounter with its version (ETag) for C13. */
export async function getEncounter(id: string): Promise<{ encounter: Encounter; etag?: string }> {
  const { data, etag } = await apiRequest<Encounter>(`/fhir/Encounter/${id}`);
  return { encounter: data, etag: etag ?? etagOf(data) };
}

/** C11: the appointment's doctor opens the visit (arrived -> in-progress). */
export async function startEncounter(id: string): Promise<Encounter> {
  const { data } = await apiRequest<Encounter>(`/fhir/Encounter/${id}/$start`, { method: 'POST' });
  return data;
}

export const CLINICAL_NOTE_URL = 'https://shp.example.org/fhir/StructureDefinition/clinical-note';

/** The visit history / clinical examination text (extension[clinical-note]). */
export function clinicalNote(e: Encounter | undefined): string {
  return e?.extension?.find((x) => x.url === CLINICAL_NOTE_URL)?.valueMarkdown ?? '';
}

/**
 * C13: record the visit reason and the history before the visit ends. Only `reasonCode[].text`, the clinical note and
 * `diagnosis` are taken by the server; the stored diagnoses are sent back unchanged. If-Match is the version shown.
 */
export async function updateEncounterNote(
  encounter: Encounter,
  etag: string | undefined,
  reason: string,
  note: string,
): Promise<{ encounter: Encounter; etag?: string }> {
  const body: Encounter = {
    resourceType: 'Encounter',
    id: encounter.id,
    status: encounter.status,
    class: encounter.class,
    subject: encounter.subject,
    reasonCode: reason.trim() ? [{ text: reason.trim() }] : [],
    diagnosis: encounter.diagnosis,
    extension: note.trim() ? [{ url: CLINICAL_NOTE_URL, valueMarkdown: note }] : [],
  };
  const { data, etag: next } = await apiRequest<Encounter>(`/fhir/Encounter/${encounter.id}`, {
    method: 'PUT',
    body,
    ifMatch: etag,
  });
  return { encounter: data, etag: next ?? etagOf(data) };
}

/** C16: record one Observation (vital sign); 422 value-out-of-range names the value that is not plausible. */
export async function createObservation(o: Observation): Promise<Observation> {
  const { data } = await apiRequest<Observation>('/fhir/Observation', { method: 'POST', body: o });
  return data;
}

/** C16 search: the patient's vital signs, newest first (search parameters: patient, category, code, _count). */
export async function searchVitalSigns(patientId: string): Promise<Observation[]> {
  const qs = new URLSearchParams({ patient: `Patient/${patientId}`, category: 'vital-signs', _count: '50' });
  const { data } = await apiRequest<Bundle>(`/fhir/Observation?${qs}`);
  return newestFirst(bundleEntries<Observation>(data), observationTime);
}

// ---------- C14, C15, C17, C18 (WEB-23) ----------

export const CONDITION_CLINICAL = 'http://terminology.hl7.org/CodeSystem/condition-clinical';
export const CONDITION_VERIFICATION = 'http://terminology.hl7.org/CodeSystem/condition-ver-status';
export const CONDITION_CATEGORY = 'http://terminology.hl7.org/CodeSystem/condition-category';
export const ICD10_SYSTEM = 'http://hl7.org/fhir/sid/icd-10';
export const ALLERGY_CLINICAL = 'http://terminology.hl7.org/CodeSystem/allergyintolerance-clinical';
export const ADDENDUM_URL = 'https://shp.example.org/fhir/StructureDefinition/addendum';

/** C17 search: the patient's Conditions (search parameters: patient, _count). */
export async function searchConditions(patientId: string): Promise<Condition[]> {
  const qs = new URLSearchParams({ patient: `Patient/${patientId}`, _count: '100' });
  const { data } = await apiRequest<Bundle>(`/fhir/Condition?${qs}`);
  return bundleEntries<Condition>(data);
}

/** C17 create: an ICD-10 diagnosis (encounter-diagnosis needs the encounter) or an underlying condition. */
export async function createCondition(c: Condition): Promise<Condition> {
  const { data } = await apiRequest<Condition>('/fhir/Condition', { method: 'POST', body: c });
  return data;
}

/** C17: a wrong diagnosis is never deleted; it is marked entered-in-error (If-Match = the shown version). */
export async function markConditionEnteredInError(c: Condition): Promise<Condition> {
  const rawClinicalCode = c.clinicalStatus?.coding?.[0]?.code === 'resolved' ? 'resolved' : 'active';
  const body: Condition = {
    ...c,
    clinicalStatus: { coding: [{ system: CONDITION_CLINICAL, code: rawClinicalCode }] },
    verificationStatus: { coding: [{ system: CONDITION_VERIFICATION, code: 'entered-in-error' }] },
  };
  const { data } = await apiRequest<Condition>(`/fhir/Condition/${c.id}`, {
    method: 'PUT',
    body,
    ifMatch: etagOf(c),
  });
  return data;
}

/** C18 search: the patient's allergies (search parameters: patient, _count). */
export async function searchAllergies(patientId: string): Promise<AllergyIntolerance[]> {
  const qs = new URLSearchParams({ patient: `Patient/${patientId}`, _count: '100' });
  const { data } = await apiRequest<Bundle>(`/fhir/AllergyIntolerance?${qs}`);
  return bundleEntries<AllergyIntolerance>(data);
}

/** C18 create: recorder and recordedDate are set by the server. */
export async function createAllergy(a: AllergyIntolerance): Promise<AllergyIntolerance> {
  const { data } = await apiRequest<AllergyIntolerance>('/fhir/AllergyIntolerance', { method: 'POST', body: a });
  return data;
}

/** C14: end the visit; 422 diagnosis-required without an encounter-diagnosis Condition. */
export async function finishEncounter(id: string): Promise<Encounter> {
  const { data } = await apiRequest<Encounter>(`/fhir/Encounter/${id}/$finish`, { method: 'POST' });
  return data;
}

/** C15: an addendum to a finished visit (1-4000 characters, If-Match = the shown version). */
export async function addAddendum(id: string, etag: string | undefined, text: string): Promise<Encounter> {
  const { data } = await apiRequest<Encounter>(`/fhir/Encounter/${id}/$addendum`, {
    method: 'POST',
    body: { text },
    ifMatch: etag,
  });
  return data;
}

/** The addenda of an Encounter (extension[addendum]: author, recordedAt, text), oldest first. */
export function addenda(e: Encounter | undefined): { author?: string; recordedAt?: string; text: string }[] {
  return (e?.extension ?? [])
    .filter((x) => x.url === ADDENDUM_URL)
    .map((x) => ({
      author: x.extension?.find((p) => p.url === 'author')?.valueReference?.reference,
      recordedAt: x.extension?.find((p) => p.url === 'recordedAt')?.valueDateTime,
      text: x.extension?.find((p) => p.url === 'text')?.valueMarkdown ?? '',
    }));
}

/** True when the Condition counts for C14: an encounter-diagnosis of the visit that is not entered-in-error. */
export function isVisitDiagnosis(c: Condition, encounterId: string): boolean {
  return (
    c.encounter?.reference === `Encounter/${encounterId}` &&
    c.category?.[0]?.coding?.[0]?.code === 'encounter-diagnosis' &&
    c.verificationStatus?.coding?.[0]?.code !== 'entered-in-error'
  );
}

/**
 * Resolve the Encounter created for a specific checked-in or fulfilled Appointment (`Appointment/{id}`).
 * Matches `e.appointment[].reference` first (production `EncounterIntake`), then falls back to same-day + practitioner
 * for legacy or mock encounters without `e.appointment`.
 */
export function resolveAppointmentEncounter(
  appointmentId: string | undefined,
  appointmentStart: string | undefined,
  practitionerRef: string | undefined,
  encounters: readonly Encounter[],
): Encounter | undefined {
  if (appointmentId) {
    const exact = encounters.find((e) => e.appointment?.some((r) => r.reference === `Appointment/${appointmentId}`));
    if (exact) return exact;
  }
  if (!appointmentStart) return undefined;
  const apptDay = new Date(Date.parse(appointmentStart) + 7 * 3600_000).toISOString().slice(0, 10);
  const sameDay = encounters.filter((e) => {
    if (!e.period?.start || e.status === 'cancelled') return false;
    const encDay = new Date(Date.parse(e.period.start) + 7 * 3600_000).toISOString().slice(0, 10);
    if (encDay !== apptDay) return false;
    if (practitionerRef && e.participant?.length) {
      return e.participant.some((p) => p.individual?.reference === practitionerRef);
    }
    return true;
  });
  return (
    sameDay.find((e) => e.status === 'in-progress') ??
    sameDay.find((e) => e.status === 'arrived') ??
    sameDay.find((e) => e.status === 'finished')
  );
}

// ---------- C22 - C26 (WEB-35) ----------

/** C22: list self and managed child/relative profiles. */
export async function listMyProfiles(): Promise<ManagedProfile[]> {
  const { data } = await apiRequest<ManagedProfile[]>('/api/v1/me/profiles');
  return data;
}

/** C23: create a profile for a dependent child under 16 (guardian declaration required). */
export async function createDependentProfile(input: CreateDependentInput): Promise<ManagedProfile> {
  const { data } = await apiRequest<ManagedProfile>('/api/v1/me/profiles/dependents', {
    method: 'POST',
    body: {
      name: {
        family: input.family.trim(),
        given: input.given.trim().split(/\s+/).filter(Boolean),
      },
      birthDate: input.birthDate,
      gender: input.gender,
      declaration: input.declaration,
    },
  });
  return data;
}

/** C24: request an OTP link to an adult relative's record (sends structured Name + phone/email). */
export async function requestRelativeLink(input: RequestRelativeLinkInput): Promise<{ requestId: string }> {
  const parts = input.name.trim().split(/\s+/).filter(Boolean);
  const family = parts[0] ?? '';
  const given = parts.slice(1);
  const { data } = await apiRequest<{ requestId: string }>('/api/v1/me/profile-links', {
    method: 'POST',
    body: {
      name: { family, given },
      birthDate: input.birthDate,
      ...(input.phone?.trim() ? { phone: input.phone.trim() } : {}),
      ...(input.email?.trim() ? { email: input.email.trim().toLowerCase() } : {}),
      scope: input.scope,
    },
  });
  return data;
}

/** C25: confirm a pending adult relative link with the 6-digit OTP. */
export async function confirmRelativeLink(requestId: string, otp: string): Promise<ManagedProfile> {
  const { data } = await apiRequest<ManagedProfile>(`/api/v1/me/profile-links/${requestId}/confirm`, {
    method: 'POST',
    body: { otp: otp.trim() },
  });
  return data;
}

/** C26: revoke a managed or authorized relative link. */
export async function revokeProfileLink(profileId: string): Promise<void> {
  await apiRequest<void>(`/api/v1/me/profile-links/${profileId}`, { method: 'DELETE' });
}

// ---------- C27, C28 (WEB-36) ----------

export interface ClaimRecordInput {
  readonly family: string;
  readonly given: string;
  readonly birthDate: string;
  readonly email: string;
  readonly phone?: string;
}

export interface ClaimRecordStatus {
  readonly status: 'claim-sent';
}

export interface ClaimRecordLinked {
  readonly status: 'linked';
  readonly patientId: string;
}

/** C27: find a matching active hospital record and send an OTP to its email on file (200 claim-sent when accepted). */
export async function claimRecord(input: ClaimRecordInput): Promise<ClaimRecordStatus> {
  const { data } = await apiRequest<ClaimRecordStatus>('/api/v1/me/claim-record', {
    method: 'POST',
    body: {
      name: {
        family: input.family.trim(),
        given: input.given.trim().split(/\s+/).filter(Boolean),
      },
      birthDate: input.birthDate,
      ...(input.email.trim() ? { email: input.email.trim().toLowerCase() } : {}),
      ...(input.phone?.trim() ? { phone: input.phone.trim() } : {}),
    },
  });
  return data;
}

/** C28: verify the 6-digit OTP to link the account to the matched record as "self". */
export async function verifyClaimRecord(otp: string): Promise<ClaimRecordLinked> {
  const { data } = await apiRequest<ClaimRecordLinked>('/api/v1/me/claim-record/verify', {
    method: 'POST',
    body: { otp: otp.trim() },
  });
  return data;
}
