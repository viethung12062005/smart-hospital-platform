import type {
  AllergyIntolerance,
  Bundle,
  Condition,
  Encounter,
  Observation,
  Patient,
  Practitioner,
} from '@medplum/fhirtypes';
import { apiRequest, bundleEntries, etagOf } from './client';
import { cccdValueOf, withCccdIdentifier } from './nationalId';

// Endpoints per docs/03-architecture/detailed-design/09-api-clinical.md (C1, C2, C3, C4, C5, C6, C9, C11, C12, C13, C16).

export interface Me {
  readonly sub: string;
  readonly roles: string[];
  /** For example Patient/p-001 or Practitioner/pr-001. */
  readonly fhirUser?: string;
  readonly name?: string;
}

/** C2: the current user; the canonical source of fhirUser (used when booking for yourself). */
export async function getMe(): Promise<Me> {
  const { data } = await apiRequest<Me>('/api/v1/me');
  return data;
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

export async function getPatient(id: string): Promise<Patient> {
  const { data } = await apiRequest<Patient>(`/fhir/Patient/${id}`);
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
  const patient: Patient = {
    resourceType: 'Patient',
    active: true,
    name: [{ family: input.family.trim(), given: input.given.trim().split(/\s+/).filter(Boolean) }],
    gender: input.gender,
    birthDate: input.birthDate,
    telecom: [
      { system: 'phone', value: input.phone.trim() },
      ...(input.email?.trim() ? [{ system: 'email' as const, value: input.email.trim() }] : []),
    ],
    address: [{ city: input.city?.trim() || undefined, district: input.district?.trim() || undefined }],
    communication: [{ language: { coding: [{ code: input.language }] }, preferred: true }],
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
  const { data, etag: saved } = await apiRequest<Patient>(`/fhir/Patient/${patient.id}`, {
    method: 'PUT',
    body: patient,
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

export async function searchPractitioners(): Promise<Practitioner[]> {
  const { data } = await apiRequest<Bundle>('/fhir/Practitioner?_count=200');
  return bundleEntries<Practitioner>(data);
}

export async function searchEncounters(q: { patient?: string; status?: string }): Promise<Encounter[]> {
  const qs = new URLSearchParams({ _sort: '-date', _count: '100' });
  if (q.patient) qs.set('patient', q.patient);
  if (q.status) qs.set('status', q.status);
  const { data } = await apiRequest<Bundle>(`/fhir/Encounter?${qs}`);
  return bundleEntries<Encounter>(data);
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
    apiRequest<Bundle>(`/fhir/Observation?${p}&category=vital-signs&_sort=-date&_count=20`),
  ]);
  return {
    conditions: bundleEntries<Condition>(c.data),
    allergies: bundleEntries<AllergyIntolerance>(a.data),
    vitals: bundleEntries<Observation>(o.data),
  };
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
  return bundleEntries<Observation>(data);
}
