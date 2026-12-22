import type {
  Appointment,
  Bundle,
  Parameters,
  Practitioner,
  PractitionerRole,
  Resource,
  Schedule,
  Slot,
} from '@medplum/fhirtypes';
import dayjs from 'dayjs';
import { apiRequest, bundleEntries, etagOf } from './client';
import { specialtyName, systemUrl } from './terminology';

// Endpoints per docs/03-architecture/detailed-design/08-api-scheduling.md (S1-S6, S8, S11, S13, S14, S16)
// and 09-api-clinical.md (C9: doctor directory).

export interface DoctorEntry {
  readonly practitioner: Practitioner;
  readonly specialty?: string;
}

const MAX_PAGES = 5;
const APPOINTMENT_MAX_PAGES = 20;

async function collectBundlePages<T extends Resource>(
  basePath: string,
  baseParams: URLSearchParams,
  maxPages = MAX_PAGES,
): Promise<{ items: T[]; truncated: boolean }> {
  const out: T[] = [];
  const seenTokens = new Set<string>();
  let token: string | undefined;
  for (let page = 0; page < maxPages; page++) {
    const qs = new URLSearchParams(baseParams);
    if (token) qs.set('_page_token', token);
    const { data } = await apiRequest<Bundle>(`${basePath}?${qs}`);
    out.push(...bundleEntries<T>(data));
    token = nextPageToken(data);
    if (!token || seenTokens.has(token)) break;
    seenTokens.add(token);
  }
  // A token left over (page cap, or a cursor that repeats) means the server still had a next link.
  return { items: out, truncated: !!token };
}

/**
 * Doctors by specialty (C9): clinical's /fhir/PractitionerRole only accepts _count (1..100) and _page_token
 * (07 §4, 09 C9), so Practitioner and PractitionerRole are fetched separately and joined/filtered client-side.
 */
export async function searchDoctors(specialty: string | undefined): Promise<DoctorEntry[]> {
  const pageParams = new URLSearchParams({ _count: '100' });
  const [roleResources, practitionerList] = await Promise.all([
    collectBundlePages<PractitionerRole | Practitioner>('/fhir/PractitionerRole', pageParams).then((r) => r.items),
    collectBundlePages<Practitioner>('/fhir/Practitioner', pageParams).then((r) => r.items),
  ]);
  const practitioners = new Map<string, Practitioner>();
  for (const p of practitionerList) {
    if (p.resourceType === 'Practitioner' && p.id) practitioners.set(`Practitioner/${p.id}`, p);
  }
  for (const r of roleResources) {
    if (r.resourceType === 'Practitioner' && r.id) practitioners.set(`Practitioner/${r.id}`, r);
  }
  const seen = new Set<string>();
  return roleResources
    .filter(
      (r): r is PractitionerRole =>
        r.resourceType === 'PractitionerRole' && r.active !== false && r.code?.[0]?.coding?.[0]?.code !== 'nurse',
    )
    .map((role) => ({
      practitioner: practitioners.get(role.practitioner?.reference ?? '') ?? { resourceType: 'Practitioner' },
      specialty: role.specialty?.[0]?.coding?.[0]?.code,
    }))
    .filter((d) => {
      if (!d.practitioner.id) return false;
      if (specialty && d.specialty !== specialty) return false;
      const key = `${d.practitioner.id}:${d.specialty ?? ''}`;
      if (seen.has(key)) return false;
      seen.add(key);
      return true;
    });
}

export interface SlotQuery {
  readonly specialty?: string;
  readonly practitioner?: string;
  readonly from: string;
  readonly to: string;
  readonly status?: string;
}

/** S8: slots in a date window (max 31 days); paginated at _count=100 per 07 §4. */
export async function searchSlots(q: SlotQuery): Promise<Slot[]> {
  const qs = new URLSearchParams({ _count: '100' });
  if (q.specialty) qs.set('specialty', q.specialty);
  if (q.practitioner) qs.set('practitioner', `Practitioner/${q.practitioner}`);
  if (q.status) qs.set('status', q.status);
  qs.append('start', `ge${q.from}`);
  qs.append('start', `lt${q.to}`);
  return (await collectBundlePages<Slot>('/fhir/Slot', qs)).items;
}

export interface SlotPageQuery {
  readonly specialty?: string;
  readonly practitioner?: string;
  /** First day, `YYYY-MM-DD`; the server reads a date-only value in Vietnam time. */
  readonly fromDate: string;
  /** Last day included, `YYYY-MM-DD`; the request sends the day after it as an exclusive bound. */
  readonly toDate: string;
  readonly pageToken?: string;
  readonly count?: number;
}

export interface SlotPage {
  readonly slots: Slot[];
  /** Opaque `_page_token` from `Bundle.link[next]`; absent on the last page. */
  readonly nextPageToken?: string;
}

/** The `_page_token` carried by the `next` link of a search Bundle, if any. */
export function nextPageToken(bundle: Bundle | undefined): string | undefined {
  const url = bundle?.link?.find((l) => l.relation === 'next')?.url;
  if (!url) return undefined;
  const query = url.includes('?') ? url.slice(url.indexOf('?') + 1) : url;
  return new URLSearchParams(query).get('_page_token') ?? undefined;
}

/** S8 with keyset pagination (07 section 4): one page of free slots sorted by start, plus the next page token. */
export async function searchSlotPage(q: SlotPageQuery): Promise<SlotPage> {
  const qs = new URLSearchParams({ status: 'free', _count: String(q.count ?? 20) });
  if (q.specialty) qs.set('specialty', q.specialty);
  if (q.practitioner) qs.set('practitioner', `Practitioner/${q.practitioner}`);
  qs.append('start', `ge${q.fromDate}`);
  qs.append('start', `lt${dayjs(q.toDate).add(1, 'day').format('YYYY-MM-DD')}`);
  if (q.pageToken) qs.set('_page_token', q.pageToken);
  const { data } = await apiRequest<Bundle>(`/fhir/Slot?${qs}`);
  return { slots: bundleEntries<Slot>(data), nextPageToken: nextPageToken(data) };
}

/** S11: book an appointment. Same idempotencyKey + same content returns the already-created appointment (double click does not create 2 appointments). */
export async function bookAppointment(input: {
  slotId: string;
  patient: string;
  comment?: string;
  channel?: 'web' | 'staff';
  idempotencyKey: string;
}): Promise<Appointment> {
  const body: Parameters = {
    resourceType: 'Parameters',
    parameter: [
      { name: 'slot', valueReference: { reference: `Slot/${input.slotId}` } },
      { name: 'patient', valueReference: { reference: input.patient } },
      ...(input.comment ? [{ name: 'comment', valueString: input.comment }] : []),
      { name: 'channel', valueCode: input.channel ?? 'web' },
    ],
  };
  const { data } = await apiRequest<Appointment>('/fhir/Appointment/$book', {
    method: 'POST',
    body,
    idempotencyKey: input.idempotencyKey,
  });
  return data;
}

export interface AppointmentQuery {
  readonly patient?: string;
  readonly practitioner?: string;
  readonly status?: string;
  readonly from?: string;
  readonly to?: string;
}

export interface AppointmentPageQuery extends AppointmentQuery {
  readonly pageToken?: string;
  readonly count?: number;
  readonly sort?: 'date' | '-date';
}

export interface AppointmentPage {
  readonly appointments: Appointment[];
  /** Opaque `_page_token` from `Bundle.link[next]`; absent on the last page. */
  readonly nextPageToken?: string;
}

function buildAppointmentParams(q: AppointmentPageQuery, defaultCount: number): URLSearchParams {
  const qs = new URLSearchParams({
    _sort: q.sort ?? 'date',
    _count: String(q.count ?? defaultCount),
  });
  if (q.patient) qs.set('patient', q.patient);
  if (q.practitioner) qs.set('practitioner', q.practitioner);
  if (q.status) qs.set('status', q.status);
  if (q.from) qs.append('date', `ge${q.from}`);
  if (q.to) qs.append('date', `lt${q.to}`);
  if (q.pageToken) qs.set('_page_token', q.pageToken);
  return qs;
}

/** S13 with keyset pagination (07 section 4): loads one page of appointments and returns the next page token if more exist. */
export async function searchAppointmentPage(q: AppointmentPageQuery): Promise<AppointmentPage> {
  const qs = buildAppointmentParams(q, 50);
  const { data } = await apiRequest<Bundle>(`/fhir/Appointment?${qs}`);
  return { appointments: bundleEntries<Appointment>(data), nextPageToken: nextPageToken(data) };
}

/** S13: at least one of patient, practitioner, date is required. */
export async function searchAppointments(q: AppointmentQuery): Promise<Appointment[]> {
  return (await searchAppointmentsCapped(q)).appointments;
}

/** As searchAppointments, and says whether the page cap left appointments unread, so counts are not totals. */
export async function searchAppointmentsCapped(
  q: AppointmentQuery,
): Promise<{ appointments: Appointment[]; truncated: boolean }> {
  const qs = buildAppointmentParams(q, 100);
  // Follow the Bundle next link so callers that need a full bounded list (e.g., patient's own appointments) get all pages.
  const { items, truncated } = await collectBundlePages<Appointment>('/fhir/Appointment', qs, APPOINTMENT_MAX_PAGES);
  const seen = new Set<string>();
  const appointments = items.filter((appointment) => {
    if (!appointment.id) return true;
    if (seen.has(appointment.id)) return false;
    seen.add(appointment.id);
    return true;
  });
  return { appointments, truncated };
}

/** S12: read a single Appointment by ID. */
export async function getAppointment(id: string): Promise<Appointment> {
  const { data } = await apiRequest<Appointment>(`/fhir/Appointment/${id}`);
  return data;
}

/** S14: cancel; needs the If-Match of the version being displayed (avoids cancelling a version someone else changed). */
export async function cancelAppointment(
  appt: Appointment,
  reason: string,
  idempotencyKey: string,
): Promise<Appointment> {
  const { data } = await apiRequest<Appointment>(`/fhir/Appointment/${appt.id}/$cancel`, {
    method: 'POST',
    body: { resourceType: 'Parameters', parameter: [{ name: 'reason', valueCode: reason }] },
    idempotencyKey,
    ifMatch: etagOf(appt),
  });
  return data;
}

/** S15: reschedule; atomically books the new slot and cancels the old appointment. */
export async function rescheduleAppointment(input: {
  appointment: Appointment;
  slotId: string;
  comment?: string;
  idempotencyKey: string;
}): Promise<Appointment> {
  const comment = input.comment?.trim();
  const { data } = await apiRequest<Appointment>(`/fhir/Appointment/${input.appointment.id}/$reschedule`, {
    method: 'POST',
    body: {
      slot: { reference: `Slot/${input.slotId}` },
      ...(comment ? { comment } : {}),
    },
    idempotencyKey: input.idempotencyKey,
    ifMatch: etagOf(input.appointment),
  });
  return data;
}

/** S16: Nurse check-in (booked → arrived). With `options.force`, allows same-day check-in outside the -60/+30m window. */
export async function checkIn(appt: Appointment, options?: { readonly force?: boolean }): Promise<Appointment> {
  const suffix = options?.force ? '?force=true' : '';
  const { data } = await apiRequest<Appointment>(`/fhir/Appointment/${appt.id}/$check-in${suffix}`, {
    method: 'POST',
    ifMatch: etagOf(appt),
  });
  return data;
}

/** Specialty code of an appointment: the server copies it into `specialty` (01-domain-model 4.5). */
export function appointmentSpecialty(appt: Appointment): string | undefined {
  return appt.specialty?.[0]?.coding?.[0]?.code ?? appt.serviceType?.[0]?.coding?.[0]?.code;
}

/** Patient note of an appointment: the server stores it in `comment` (01-domain-model 4.5). */
export function appointmentComment(appt: Appointment): string | undefined {
  return appt.comment ?? appt.description;
}

export function participantRef(appt: Appointment, type: 'Patient' | 'Practitioner'): string | undefined {
  return appt.participant?.find((p) => p.actor?.reference?.startsWith(`${type}/`))?.actor?.reference;
}

export function participantName(appt: Appointment, type: 'Patient' | 'Practitioner'): string {
  return appt.participant?.find((p) => p.actor?.reference?.startsWith(`${type}/`))?.actor?.display ?? '';
}

export interface ScheduleQuery {
  readonly actor?: string;
  readonly specialty?: string;
  readonly active?: boolean;
}

/** S3: find schedules (Doctors see only their own schedule). Backend caps _count at 100. */
export async function searchSchedules(q: ScheduleQuery = {}): Promise<Schedule[]> {
  const qs = new URLSearchParams({ _count: '100' });
  if (q.actor) qs.set('actor', q.actor.startsWith('Practitioner/') ? q.actor : `Practitioner/${q.actor}`);
  if (q.specialty) qs.set('specialty', q.specialty);
  if (q.active !== undefined) qs.set('active', String(q.active));
  const { data } = await apiRequest<Bundle>(`/fhir/Schedule?${qs}`);
  return bundleEntries<Schedule>(data);
}

/** S2: read a schedule by ID. */
export async function getSchedule(id: string): Promise<Schedule> {
  const { data } = await apiRequest<Schedule>(`/fhir/Schedule/${id}`);
  return data;
}

export interface CreateScheduleInput {
  readonly practitionerId: string;
  readonly practitionerDisplay?: string;
  readonly specialty: string;
  readonly active: boolean;
  readonly comment?: string;
}

/** S1: create a doctor's work schedule (Nurse, Admin). */
export async function createSchedule(input: CreateScheduleInput): Promise<Schedule> {
  const comment = input.comment?.trim();
  const body: Schedule = {
    resourceType: 'Schedule',
    active: input.active,
    actor: [
      {
        reference: `Practitioner/${input.practitionerId}`,
        ...(input.practitionerDisplay ? { display: input.practitionerDisplay } : {}),
      },
    ],
    specialty: [
      {
        coding: [
          {
            system: systemUrl('specialty'),
            code: input.specialty,
            display: specialtyName(input.specialty),
          },
        ],
      },
    ],
    ...(comment ? { comment } : {}),
  };
  const { data } = await apiRequest<Schedule>('/fhir/Schedule', { method: 'POST', body });
  return data;
}

export interface UpdateScheduleInput {
  readonly schedule: Schedule;
  readonly active: boolean;
  readonly comment?: string;
}

/** S4: edit a schedule's active flag and notes (Nurse, Admin). Requires If-Match. */
export async function updateSchedule(input: UpdateScheduleInput): Promise<Schedule> {
  const comment = input.comment?.trim();
  const body: Schedule = {
    resourceType: 'Schedule',
    id: input.schedule.id,
    active: input.active,
    actor: input.schedule.actor,
    specialty: input.schedule.specialty,
    ...(input.schedule.planningHorizon ? { planningHorizon: input.schedule.planningHorizon } : {}),
    ...(comment ? { comment } : {}),
  };
  const { data } = await apiRequest<Schedule>(`/fhir/Schedule/${input.schedule.id}`, {
    method: 'PUT',
    body,
    ifMatch: etagOf(input.schedule),
  });
  return data;
}

export interface ScheduleTemplateInput {
  readonly weekday: number;
  readonly startTime: string;
  readonly endTime: string;
  readonly slotMinutes: number;
  readonly validFrom: string;
  readonly validTo: string | null;
}

export interface ScheduleTemplate extends ScheduleTemplateInput {
  readonly id: string;
}

export interface ScheduleTemplatesResult {
  readonly templates: ScheduleTemplate[];
  readonly etag?: string;
}

export interface ReplaceTemplatesResult {
  readonly templates: ScheduleTemplate[];
  readonly affectedFutureSlots: number;
  readonly etag?: string;
}

/** S6: read a schedule's weekly template rows along with its ETag. */
export async function getScheduleTemplates(scheduleId: string): Promise<ScheduleTemplatesResult> {
  const { data, etag } = await apiRequest<{ templates: ScheduleTemplate[] }>(
    `/api/v1/scheduling/schedules/${scheduleId}/templates`,
  );
  return { templates: data.templates, etag };
}

/** S5: replace a schedule's entire weekly template in one transaction (Nurse, Admin). */
export async function replaceScheduleTemplates(
  scheduleId: string,
  templates: readonly ScheduleTemplateInput[],
  ifMatch: string | undefined,
): Promise<ReplaceTemplatesResult> {
  const { data, etag } = await apiRequest<{ templates: ScheduleTemplate[]; affectedFutureSlots: number }>(
    `/api/v1/scheduling/schedules/${scheduleId}/templates`,
    {
      method: 'PUT',
      body: { templates },
      ifMatch,
    },
  );
  return { templates: data.templates, affectedFutureSlots: data.affectedFutureSlots, etag };
}

export function schedulePractitionerId(schedule: Schedule): string | undefined {
  const ref = schedule.actor?.[0]?.reference;
  return ref?.startsWith('Practitioner/') ? ref.slice('Practitioner/'.length) : ref?.split('/')[1];
}

export function scheduleSpecialtyCode(schedule: Schedule): string | undefined {
  return schedule.specialty?.[0]?.coding?.[0]?.code;
}

export interface GenerateSlotsResult {
  readonly created: number;
  readonly skippedExisting: number;
}

/** S7: generate slots from the effective weekly template for a date range (Nurse, Admin). Safe to repeat. */
export async function generateSlots(scheduleId: string, from: string, to: string): Promise<GenerateSlotsResult> {
  const { data } = await apiRequest<GenerateSlotsResult>(`/api/v1/scheduling/schedules/${scheduleId}/slots:generate`, {
    method: 'POST',
    body: { from, to },
  });
  return data;
}

/** S9: block a free slot (Nurse, Admin). 409 slot-has-appointment when a valid appointment holds the slot. */
export async function blockSlot(slot: Slot, reason: string, idempotencyKey: string): Promise<Slot> {
  const { data } = await apiRequest<Slot>(`/fhir/Slot/${slot.id}/$block`, {
    method: 'POST',
    body: { reason },
    idempotencyKey,
    ifMatch: etagOf(slot),
  });
  return data;
}

/** S10: unblock a blocked slot (busy-unavailable → free). 409 invalid-state-transition otherwise. */
export async function unblockSlot(slot: Slot, idempotencyKey: string): Promise<Slot> {
  const { data } = await apiRequest<Slot>(`/fhir/Slot/${slot.id}/$unblock`, {
    method: 'POST',
    idempotencyKey,
    ifMatch: etagOf(slot),
  });
  return data;
}

export type LeaveShift = 'all' | 'morning' | 'afternoon' | 'evening';
export type LeaveRequestStatus = 'pending' | 'approved' | 'rejected' | 'cancelled';

export interface LeaveRequest {
  readonly id: string;
  readonly versionId: number;
  readonly scheduleId: string;
  readonly practitionerId: string;
  readonly practitionerDisplay?: string | null;
  readonly specialty: string;
  readonly fromDate: string;
  readonly toDate: string;
  readonly shift: LeaveShift;
  readonly reason: string;
  readonly status: LeaveRequestStatus;
  readonly requestedBy: string;
  readonly createdAt: string;
  readonly reviewedBy?: string | null;
  readonly reviewedByRole?: string | null;
  readonly reviewedAt?: string | null;
  readonly reviewNote?: string | null;
  readonly blockedSlotsCount: number;
  readonly freeSlotsCount: number;
  readonly bookedConflictCount: number;
}

/** S19: list doctor leave requests (Nurse/Admin see all or filter by practitioner; Doctor sees own). */
export async function listLeaveRequests(params?: {
  status?: string;
  practitionerId?: string;
}): Promise<LeaveRequest[]> {
  const qs = new URLSearchParams();
  if (params?.status) qs.set('status', params.status);
  if (params?.practitionerId) qs.set('practitionerId', params.practitionerId);
  const suffix = qs.toString() ? `?${qs.toString()}` : '';
  const { data } = await apiRequest<{ items: LeaveRequest[] }>(`/api/v1/scheduling/leave-requests${suffix}`);
  return data.items;
}

/** S20: submit a doctor leave request for coordinator/admin approval (requires >= 1 day notice). */
export async function submitLeaveRequest(
  scheduleId: string,
  input: { fromDate: string; toDate: string; shift: LeaveShift; reason: string },
): Promise<LeaveRequest> {
  const { data } = await apiRequest<LeaveRequest>(`/api/v1/scheduling/schedules/${scheduleId}/leave-requests`, {
    method: 'POST',
    body: input,
  });
  return data;
}

/** S21: cancel a pending leave request. */
export async function cancelLeaveRequest(leaveRequestId: string): Promise<LeaveRequest> {
  const { data } = await apiRequest<LeaveRequest>(`/api/v1/scheduling/leave-requests/${leaveRequestId}/cancel`, {
    method: 'POST',
  });
  return data;
}

/** S22: approve or reject a pending leave request (Nurse or Admin only; auto-blocks free slots on approval). */
export async function reviewLeaveRequest(
  leaveRequestId: string,
  input: { decision: 'approved' | 'rejected'; note?: string },
): Promise<LeaveRequest> {
  const { data } = await apiRequest<LeaveRequest>(`/api/v1/scheduling/leave-requests/${leaveRequestId}/review`, {
    method: 'POST',
    body: input,
  });
  return data;
}
