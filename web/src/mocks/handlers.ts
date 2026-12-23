import type {
  AllergyIntolerance,
  Appointment,
  Bundle,
  Condition,
  Encounter,
  Observation,
  OperationOutcome,
  Parameters,
  Patient,
  Practitioner,
  PractitionerRole,
  Resource,
  Schedule,
} from '@medplum/fhirtypes';
import dayjs from 'dayjs';
import { http, HttpResponse, type HttpResponseResolver } from 'msw';
import type { AdminUserAccount, ManagedProfile, ProfileRelationship, ProfileScope } from '@/api/clinical';
import type { LeaveRequest, LeaveShift, ScheduleTemplateInput } from '@/api/scheduling';
import type { TimelineItem, TimelineType } from '@/api/clinical';
import { SPECIALTIES } from '@/api/terminology';
import { VN_TIMEZONE, vnToday } from '@/api/vnTime';
import { decodeJwtPayload, rolesFromClaims, type Role } from '@/auth/roles';
import { MOCK_USERS } from '@/auth/session';
import {
  hasTemplateErrors,
  MAX_COMMENT_LENGTH,
  type TemplateRowDraft,
  validateTemplateRows,
} from '@/pages/staff/scheduleValidation';
import {
  CCCD_CONSENT_URL,
  CCCD_REASON_MAX,
  CCCD_REASON_MIN,
  CCCD_REASON_URL,
  CCCD_SYSTEM,
  checkCccdMismatch,
  isMaskedCccd,
  isValidCccdFormat,
  maskCccd,
} from '@/api/nationalId';
import { aiHandlers, resetAiMock } from './ai';
import { auditHandlers, resetAuditMock } from './audit';
import { createDb, type MockDb } from './data';
import { seedDocuments, toDocumentReference, type MockDocument, type MockUpload } from './documents';

/**
 * Mock server for mock mode and tests. Mimics the 08-api-scheduling / 09-api-clinical contracts closely enough for the UI:
 * error format (OperationOutcome), Idempotency-Key, If-Match/ETag, rules BR-02/03/04 and 409 with suggested slots.
 * It does not replace backend tests; once the backend has real endpoints, run `npm run dev` (no mock) to try them.
 */
let db: MockDb = createDb();
const idempotency = new Map<string, { body: string; appointmentId: string }>();
let scheduleSeq = 0;
/** Accounts that registered themselves in this session (token sub -> Patient/<id>). */
const registrations = new Map<string, string>();
/** C20 break-glass sessions opened in this session: `${sub}|${patientId}` -> end time (epoch ms). */
const breakGlass = new Map<string, number>();
/** Clear-text CCCD vault in mock memory (patientId -> 12-digit number), never echoed in normal GET/PUT. */
const nationalIds = new Map<string, string>();
/** Record claim attempts and open challenges per account subject (C27/C28). */
const claimAttempts = new Map<string, number>();
const openClaims = new Map<string, { patientId?: string; failures: number; used: boolean }>();
/** Notification preferences per account subject (N3/N4). */
const notificationPrefs = new Map<
  string,
  { channels: string[]; locale: 'vi' | 'en'; quietHours?: { start: string; end: string }; version: number }
>();

function normalizePhone(phone: string): string {
  const digits = phone.replace(/\s+/g, '');
  return digits.startsWith('+84') ? `0${digits.slice(3)}` : digits;
}

interface MockProfileLink {
  profileId: string;
  accountSub: string;
  patientId: string;
  relationship: Exclude<ProfileRelationship, 'self'>;
  scope: ProfileScope;
  status: 'active' | 'pending' | 'revoked';
  expiresAt: string | null;
}

interface MockPendingLink {
  requestId: string;
  accountSub: string;
  patientId?: string;
  scope: 'booking' | 'records';
  attempts: number;
}

function defaultProfileLinks(): MockProfileLink[] {
  return [
    {
      profileId: 'link-default-child-1',
      accountSub: 'mock-patient',
      patientId: 'p-003',
      relationship: 'guardian',
      scope: 'full',
      status: 'active',
      expiresAt: null,
    },
    {
      profileId: 'link-proxy-1',
      accountSub: 'mock-patient',
      patientId: 'p-002',
      relationship: 'proxy',
      scope: 'booking',
      status: 'active',
      expiresAt: dayjs().add(12, 'month').toISOString(),
    },
  ];
}

let profileLinks: MockProfileLink[] = defaultProfileLinks();
const pendingLinks = new Map<string, MockPendingLink>();
let linkSeq = 0;
let apptSeq = 0;
let staffSeq = 0;

function defaultAdminAccounts(currentDb: MockDb): AdminUserAccount[] {
  const nowIso = new Date().toISOString();
  const base: AdminUserAccount[] = [
    {
      subject: 'mock-admin',
      fhirUser: 'Practitioner/pr-201',
      roles: ['admin'],
      disabled: false,
      version: 1,
      username: 'admin.huy',
      email: 'admin.huy@shp.local',
      displayName: 'Phạm Quang Huy',
      totpConfigured: true,
      requireTotp: true,
      createdAt: nowIso,
      updatedAt: nowIso,
    },
    {
      subject: 'mock-nurse',
      fhirUser: 'Practitioner/pr-101',
      roles: ['nurse'],
      disabled: false,
      version: 1,
      username: 'dd.thuha',
      email: 'dd.thuha@shp.local',
      displayName: 'ĐD. Trần Thu Hà',
      totpConfigured: true,
      requireTotp: true,
      createdAt: nowIso,
      updatedAt: nowIso,
    },
  ];
  for (const p of currentDb.practitioners.slice(0, 4)) {
    if (!p.id) continue;
    const isMockDoc = p.id === 'pr-001';
    const fullName =
      p.name?.[0]?.text ??
      [...(p.name?.[0]?.prefix ?? []), p.name?.[0]?.family, ...(p.name?.[0]?.given ?? [])].filter(Boolean).join(' ');
    base.push({
      subject: isMockDoc ? 'mock-doctor' : `kc-${p.id}`,
      fhirUser: `Practitioner/${p.id}`,
      roles: ['doctor'],
      disabled: false,
      version: 1,
      username: `bs.${p.id.replace('-', '')}`,
      email: `bs.${p.id.replace('-', '')}@shp.local`,
      displayName: fullName,
      totpConfigured: true,
      requireTotp: true,
      createdAt: nowIso,
      updatedAt: nowIso,
    });
  }
  return base;
}

let adminAccounts: AdminUserAccount[] = defaultAdminAccounts(db);

function duplicateOf(phone: string, birthDate: string): boolean {
  const norm = normalizePhone(phone);
  return db.patients.some(
    (p) =>
      p.birthDate === birthDate &&
      p.telecom?.some((t) => t.system === 'phone' && normalizePhone(t.value ?? '') === norm),
  );
}

function newPatient(
  family: string,
  given: string[],
  gender: Patient['gender'],
  birthDate: string,
  phone: string,
  email?: string,
): Patient {
  const n = db.patients.length + 1;
  const patient: Patient = {
    resourceType: 'Patient',
    id: `p-new-${n}`,
    active: true,
    meta: { versionId: '1' },
    identifier: [{ system: 'urn:shp:mrn', value: `BN-2026-${String(n).padStart(6, '0')}` }],
    name: [{ family, given }],
    gender,
    birthDate,
    telecom: [{ system: 'phone', value: phone }, ...(email ? [{ system: 'email' as const, value: email }] : [])],
  };
  db.patients.push(patient);
  return patient;
}

export function resetMockDb(): void {
  db = createDb();
  registrations.clear();
  breakGlass.clear();
  nationalIds.clear();
  claimAttempts.clear();
  openClaims.clear();
  profileLinks = defaultProfileLinks();
  pendingLinks.clear();
  linkSeq = 0;
  staffSeq = 0;
  adminAccounts = defaultAdminAccounts(db);
  idempotency.clear();
  scheduleSeq = 0;
  documents = seedDocuments();
  uploads.clear();
  notificationPrefs.clear();
  resetAiMock();
  resetAuditMock();
}

export function mockDb(): MockDb {
  return db;
}

/** Patients a mock doctor has no care relationship with (AC-06.2). */
const NO_CARE_PATIENTS = ['p-003'];
/**
 * The types C19 accepts. Not imported from api/clinical: the mocks load before each test file, and a value import would
 * load the API client ahead of the tests that replace its session module.
 */
const TIMELINE_TYPES: readonly TimelineType[] = ['encounter', 'observation', 'condition', 'allergy', 'document'];
/** Patients for whom the document service never answers, to see the timeline without its documents (C19 `partial`). */
const DOCUMENTS_DOWN_PATIENTS = ['p-004'];
/** Files are PUT to and read from this fake storage, never to the API (10 §2). */
const STORAGE = '/mock-storage';
const DOCUMENT_TYPES = ['11502-2', '18748-4', '57833-6', '57133-1', '34133-9', '51851-4'];
let documents: MockDocument[] = seedDocuments();
const uploads = new Map<string, MockUpload>();

/** The items C19 merges, shaped as the server sends them (codes, no doctor name); newest first. */
function timelineItems(patientId: string): TimelineItem[] {
  const of = (ref: string | undefined) => ref === `Patient/${patientId}`;
  const items: (Omit<TimelineItem, 'time'> & { time: string | undefined })[] = [
    ...db.encounters
      .filter((e) => of(e.subject?.reference))
      .map((e) => {
        const doctor = e.participant?.[0]?.individual?.reference?.split('/')[1];
        const specialty = db.roles.find((r) => r.practitioner?.reference === `Practitioner/${doctor}`)?.specialty?.[0]
          ?.coding?.[0]?.code;
        return {
          time: e.period?.start,
          type: 'encounter' as const,
          id: e.id!,
          title: specialty ? `Visit: ${specialty}` : 'Visit',
          summary: e.reasonCode?.[0]?.text ?? e.status,
          practitioner: doctor ? { id: doctor } : undefined,
          ref: `Encounter/${e.id}`,
        };
      }),
    ...db.observations
      .filter((o) => of(o.subject?.reference))
      .map((o) => ({
        time: o.effectiveDateTime,
        type: 'observation' as const,
        id: o.id!,
        title: o.code?.text ?? o.code?.coding?.[0]?.display ?? o.code?.coding?.[0]?.code,
        summary: o.valueQuantity ? `${o.valueQuantity.value} ${o.valueQuantity.unit}` : undefined,
        ref: `Observation/${o.id}`,
      })),
    ...db.conditions
      .filter((c) => of(c.subject?.reference))
      .map((c) => ({
        time: c.recordedDate ?? c.onsetDateTime,
        type: 'condition' as const,
        id: c.id!,
        title: c.code?.text ?? c.code?.coding?.[0]?.display ?? c.code?.coding?.[0]?.code,
        summary: c.clinicalStatus?.coding?.[0]?.code,
        ref: `Condition/${c.id}`,
      })),
    ...db.allergies
      .filter((a) => of(a.patient?.reference))
      .map((a) => ({
        time: a.recordedDate,
        type: 'allergy' as const,
        id: a.id!,
        title: a.code?.text,
        summary: a.criticality,
        ref: `AllergyIntolerance/${a.id}`,
      })),
    ...documents
      .filter(
        (d) => d.patientId === patientId && d.state === 'available' && !DOCUMENTS_DOWN_PATIENTS.includes(patientId),
      )
      .map((d) => ({
        time: d.date,
        id: d.id,
        title: d.title,
        type: 'document' as const,
        ref: `DocumentReference/${d.id}`,
      })),
  ];
  return items
    .filter((i): i is TimelineItem => !!i.time)
    .map((i) => ({ ...i, time: dayjs(i.time).toISOString() }))
    .sort((a, b) => b.time.localeCompare(a.time) || a.id.localeCompare(b.id));
}
/** Minutes a C20 session lasts (09 §3). */
const BREAK_GLASS_MINUTES = 60;

function inBreakGlass(me: Caller, patientId: string | undefined): boolean {
  const until = breakGlass.get(`${me.sub}|${patientId ?? ''}`);
  return until !== undefined && until > Date.now();
}

function noCare(me: Caller, patientId: string): boolean {
  return NO_CARE_PATIENTS.includes(patientId) && !inBreakGlass(me, patientId);
}
/** Plausible ranges of the vital signs (SRS BR vital-ranges; 09 C16), as the server checks them. */
const PLAUSIBLE: Record<string, readonly [number, number]> = {
  '8310-5': [30, 43],
  '8867-4': [20, 250],
  '9279-1': [4, 80],
  '59408-5': [50, 100],
  '8480-6': [50, 260],
  '8462-4': [30, 160],
  '29463-7': [0.5, 300],
  '8302-2': [30, 250],
};

const MESSAGES: Record<string, [string, string]> = {
  'slot-unavailable': ['Giờ khám này không còn trống.', 'This time slot is no longer available.'],
  'max-future-appointments': ['Bạn đã có 3 lịch hẹn sắp tới.', 'You already have 3 upcoming appointments.'],
  'outside-booking-window': ['Chỉ đặt được lịch trong 30 ngày tới.', 'You can only book within the next 30 days.'],
  'cancellation-too-late': [
    'Chỉ hủy được trước giờ khám ít nhất 2 giờ.',
    'You can only cancel at least 2 hours before.',
  ],
  'invalid-state-transition': [
    'Lịch hẹn không còn ở trạng thái cho phép thao tác này.',
    'The appointment state does not allow this.',
  ],
  'not-a-dependent': [
    'Chỉ tạo được hồ sơ trẻ em cho người dưới 16 tuổi.',
    'Dependent profiles are only allowed for children under 16.',
  ],
  'profile-limit': ['Mỗi tài khoản chỉ quản lý tối đa 10 hồ sơ.', 'Each account can manage at most 10 profiles.'],
  'idempotency-key-required': ['Thiếu Idempotency-Key.', 'Idempotency-Key is required.'],
  'idempotency-key-reused': [
    'Idempotency-Key đã dùng cho yêu cầu khác.',
    'Idempotency-Key was used for a different request.',
  ],
  'precondition-required': ['Thiếu If-Match.', 'If-Match is required.'],
  'version-conflict': ['Dữ liệu đã thay đổi, hãy tải lại.', 'The record changed, please reload.'],
  'value-out-of-range': ['Giá trị ngoài khoảng hợp lý.', 'The value is outside the plausible range.'],
  'diagnosis-required': [
    'Cần ít nhất một chẩn đoán của lần khám trước khi kết thúc.',
    'The visit needs at least one diagnosis before it can be finished.',
  ],
  'business-rule': [
    'Ngoài khung giờ check-in (60 phút trước đến 30 phút sau giờ hẹn).',
    'Outside the check-in window.',
  ],
  'checkin-out-of-window': [
    'Ngoài khung giờ check-in (60 phút trước đến 30 phút sau giờ hẹn).',
    'Outside the check-in window (60 minutes before to 30 minutes after the appointment time).',
  ],
  'no-care-relationship': [
    'Bạn chưa có quan hệ điều trị với bệnh nhân này.',
    'You have no care relationship with this patient.',
  ],
  forbidden: ['Bạn không có quyền thực hiện thao tác này.', 'You are not allowed to do this.'],
  'not-found': ['Không tìm thấy.', 'Not found.'],
  unauthenticated: ['Chưa đăng nhập.', 'Not signed in.'],
  'validation-failed': ['Dữ liệu không hợp lệ.', 'Validation failed.'],
  'already-registered': ['Tài khoản này đã có hồ sơ.', 'This account already has a record.'],
  'duplicate-patient-suspected': [
    'Đã có hồ sơ trùng số điện thoại và ngày sinh. Không tạo hồ sơ mới.',
    'A record with the same phone number and date of birth already exists. No new record was created.',
  ],
  'slot-has-appointment': [
    'Slot đã có lịch hẹn, hãy hủy hoặc đổi lịch hẹn trước.',
    'The slot has an appointment; cancel or reschedule it first.',
  ],
  'schedule-inactive': ['Lịch làm việc không còn hoạt động.', 'The schedule is inactive.'],
  'otp-invalid': ['Mã OTP không đúng hoặc đã hết hạn.', 'Invalid or expired OTP code.'],
  'otp-locked': ['Nhập sai OTP quá số lần cho phép, hãy thử lại sau.', 'Too many wrong OTP attempts.'],
  'otp-rate-limited': ['Bạn đã gửi quá nhiều yêu cầu OTP.', 'Too many OTP requests.'],
  'record-already-linked': [
    'Hồ sơ này đã được liên kết với một tài khoản khác. Vui lòng đến quầy tiếp đón để xác minh.',
    'This record is already linked to another account. Please go to the counter for verification.',
  ],
};

function problemJson(request: Request, status: number, code: string) {
  const en = request.headers.get('Accept-Language')?.startsWith('en');
  const msg = MESSAGES[code] ?? ['Lỗi', 'Error'];
  const detail = en ? msg[1] : msg[0];
  return HttpResponse.json(
    { type: `https://shp.example.org/problems/${code}`, title: detail, status, code, detail },
    {
      status,
      headers: { 'Content-Type': 'application/problem+json', 'X-Request-Id': `mock-${Date.now().toString(16)}` },
    },
  );
}

const canReadSchedule = (me: Caller) =>
  me.roles.includes('nurse') || me.roles.includes('admin') || me.roles.includes('doctor');
const canManageSchedule = (me: Caller) => me.roles.includes('nurse') || me.roles.includes('admin');
const isDoctorOnly = (me: Caller) => me.roles.includes('doctor') && !canManageSchedule(me);

function matchingLeaveSlots(scheduleId: string, fromDate: string, toDate: string, shift: LeaveShift) {
  return db.slots.filter((s) => {
    if (s.schedule?.reference !== `Schedule/${scheduleId}` || !s.start) return false;
    const dt = dayjs(s.start).tz(VN_TIMEZONE);
    const dayStr = dt.format('YYYY-MM-DD');
    if (dayStr < fromDate || dayStr > toDate) return false;
    if (shift === 'morning') return dt.hour() < 12;
    if (shift === 'afternoon') return dt.hour() >= 12 && dt.hour() < 17;
    if (shift === 'evening') return dt.hour() >= 17;
    return true;
  });
}

function enrichLeaveImpact(r: LeaveRequest): LeaveRequest {
  const slots = matchingLeaveSlots(r.scheduleId, r.fromDate, r.toDate, r.shift);
  let freeSlotsCount = 0;
  let bookedConflictCount = 0;
  for (const s of slots) {
    if (s.status === 'free') freeSlotsCount += 1;
    else if (s.status === 'busy') bookedConflictCount += 1;
  }
  return { ...r, freeSlotsCount, bookedConflictCount };
}

function outcome(request: Request, status: number, code: string, extra: Partial<OperationOutcome> = {}) {
  const en = request.headers.get('Accept-Language')?.startsWith('en');
  const msg = MESSAGES[code] ?? ['Lỗi', 'Error'];
  const body: OperationOutcome = {
    resourceType: 'OperationOutcome',
    issue: [
      {
        severity: 'error',
        code: 'processing',
        diagnostics: en ? msg[1] : msg[0],
        details: { coding: [{ system: 'https://shp.example.org/fhir/CodeSystem/error', code }] },
      },
    ],
    ...extra,
  };
  return HttpResponse.json(body, { status, headers: { 'X-Request-Id': `mock-${Date.now().toString(16)}` } });
}

function bundle(resources: Resource[]): Bundle {
  return {
    resourceType: 'Bundle',
    type: 'searchset',
    total: resources.length,
    entry: resources.map((resource) => ({ resource })),
  };
}

function withEtag(resource: Resource, status = 200) {
  return HttpResponse.json(resource, { status, headers: { ETag: `W/"${resource.meta?.versionId ?? '1'}"` } });
}

interface Caller {
  sub: string;
  roles: Role[];
  fhirUser?: string;
}

function caller(request: Request): Caller | undefined {
  const auth = request.headers.get('Authorization');
  if (!auth?.startsWith('Bearer ')) return undefined;
  const claims = decodeJwtPayload(auth.slice(7));
  const roles = rolesFromClaims(claims);
  const known = Object.values(MOCK_USERS).find((u) => u.sub === claims['sub']);
  return { sub: String(claims['sub'] ?? ''), roles, fhirUser: known?.fhirUser };
}

/** Wrap a handler: requires sign-in like the real gateway. */
function authed(
  resolver: (args: { request: Request; params: Record<string, string>; me: Caller }) => Response | Promise<Response>,
): HttpResponseResolver {
  return ({ request, params }) => {
    const me = caller(request);
    if (!me) return outcome(request, 401, 'unauthenticated');
    return resolver({ request, params: params as Record<string, string>, me });
  };
}

/** Filter dates by a parameter's ge/gt/le/lt values. */
function inRange(value: string | undefined, filters: string[]): boolean {
  if (!value) return false;
  const v = dayjs(value);
  return filters.every((f) => {
    const op = f.slice(0, 2);
    const d = dayjs(f.slice(2));
    if (op === 'ge') return !v.isBefore(d);
    if (op === 'gt') return v.isAfter(d);
    if (op === 'le') return !v.isAfter(d);
    if (op === 'lt') return v.isBefore(d);
    return true;
  });
}

const strip = (s: string) => s.normalize('NFD').replace(/[̀-ͯ]/g, '').replace(/đ/gi, 'd').toLowerCase();

function patientFullName(p: Patient): string {
  const n = p.name?.[0];
  return [n?.family, ...(n?.given ?? [])].filter(Boolean).join(' ');
}

function shortenDisplayName(name: string): string {
  const parts = name.trim().split(/\s+/);
  if (parts.length <= 1) return name;
  return [...parts.slice(0, -1).map((p) => `${p[0]}.`), parts[parts.length - 1]].join(' ');
}

function activeLinksFor(sub: string): MockProfileLink[] {
  const now = dayjs();
  return profileLinks.filter(
    (l) => l.accountSub === sub && l.status === 'active' && (!l.expiresAt || dayjs(l.expiresAt).isAfter(now)),
  );
}

function countedLinksFor(sub: string): MockProfileLink[] {
  const now = dayjs();
  return profileLinks.filter(
    (l) =>
      l.accountSub === sub &&
      (l.status === 'active' || l.status === 'pending') &&
      (!l.expiresAt || dayjs(l.expiresAt).isAfter(now)),
  );
}

function isFutureBooked(a: Appointment): boolean {
  return a.status === 'booked' && dayjs(a.start).isAfter(dayjs());
}

function isOwnOrLinkedPatientRef(me: Caller, patientRef: string | undefined): boolean {
  if (!patientRef) return false;
  const ownRef = me.fhirUser ?? registrations.get(me.sub);
  if (ownRef === patientRef) return true;
  const pid = patientRef.replace(/^Patient\//, '');
  return activeLinksFor(me.sub).some((l) => l.patientId === pid);
}

export const handlers = [
  ...aiHandlers,
  ...auditHandlers,

  http.get(
    '/api/v1/me',
    authed(({ me }) => {
      const resolvedFhirUser = me.fhirUser ?? registrations.get(me.sub);
      let resolvedName: string | undefined;
      if (resolvedFhirUser?.startsWith('Patient/')) {
        const pid = resolvedFhirUser.slice('Patient/'.length);
        const pt = db.patients.find((p) => p.id === pid);
        if (pt) resolvedName = patientFullName(pt);
      } else if (resolvedFhirUser?.startsWith('Practitioner/')) {
        const prid = resolvedFhirUser.slice('Practitioner/'.length);
        const pr = db.practitioners.find((p) => p.id === prid);
        if (pr) {
          resolvedName =
            pr.name?.[0]?.text ??
            [...(pr.name?.[0]?.prefix ?? []), pr.name?.[0]?.family, ...(pr.name?.[0]?.given ?? [])]
              .filter(Boolean)
              .join(' ');
        }
      }
      if (!resolvedName) {
        resolvedName = Object.values(MOCK_USERS).find((u) => u.sub === me.sub)?.name;
      }
      return HttpResponse.json({
        sub: me.sub,
        roles: me.roles,
        fhirUser: resolvedFhirUser,
        ...(resolvedName ? { name: resolvedName } : {}),
        linkedProfiles: activeLinksFor(me.sub).map((l) => ({
          patientId: l.patientId,
          relationship: l.relationship,
          scope: l.scope,
          expiresAt: l.expiresAt,
        })),
      });
    }),
  ),

  // C22: list self and managed child/relative profiles
  http.get(
    '/api/v1/me/profiles',
    authed(({ request, me }) => {
      if (!me.roles.includes('patient')) return problemJson(request, 403, 'forbidden');
      const ownRef = me.fhirUser ?? registrations.get(me.sub);
      const ownId = ownRef?.startsWith('Patient/') ? ownRef.slice('Patient/'.length) : undefined;
      const own = ownId ? db.patients.find((p) => p.id === ownId) : undefined;
      const out: ManagedProfile[] = own
        ? [
            {
              profileId: 'self',
              patientId: own.id!,
              displayName: patientFullName(own),
              relationship: 'self',
              scope: 'full',
              status: 'active',
              expiresAt: null,
            },
          ]
        : [];
      for (const l of countedLinksFor(me.sub)) {
        const pt = db.patients.find((p) => p.id === l.patientId);
        if (!pt) continue;
        const full = patientFullName(pt);
        out.push({
          profileId: l.profileId,
          patientId: l.patientId,
          displayName: l.status === 'active' ? full : shortenDisplayName(full),
          relationship: l.relationship,
          scope: l.scope,
          status: l.status,
          expiresAt: l.expiresAt,
        });
      }
      return HttpResponse.json(out);
    }),
  ),

  // C23: create a profile for a dependent child under 16
  http.post(
    '/api/v1/me/profiles/dependents',
    authed(async ({ request, me }) => {
      if (!me.roles.includes('patient')) return problemJson(request, 403, 'forbidden');
      const body = (await request.json()) as {
        name?: { family?: string; given?: string[] };
        birthDate?: string;
        gender?: Patient['gender'];
        declaration?: boolean;
      };
      if (
        !body.declaration ||
        !body.name?.family?.trim() ||
        !body.name?.given?.length ||
        !body.birthDate ||
        !body.gender
      ) {
        return problemJson(request, 400, 'validation-failed');
      }
      const birth = dayjs(body.birthDate);
      const today = vnToday();
      if (!birth.isValid() || birth.isAfter(today) || today.diff(birth, 'year') >= 16) {
        return problemJson(request, 422, 'not-a-dependent');
      }
      if (countedLinksFor(me.sub).length >= 10) {
        return problemJson(request, 422, 'profile-limit');
      }
      const fullName = `${body.name.family.trim()} ${body.name.given.join(' ').trim()}`;
      if (db.patients.some((p) => p.birthDate === body.birthDate && strip(patientFullName(p)) === strip(fullName))) {
        return problemJson(request, 422, 'duplicate-patient-suspected');
      }
      const ownRef = me.fhirUser ?? registrations.get(me.sub);
      const ownId = ownRef?.startsWith('Patient/') ? ownRef.slice('Patient/'.length) : undefined;
      const guardian = ownId ? db.patients.find((p) => p.id === ownId) : undefined;
      const guardianPhone = guardian?.telecom?.find((t) => t.system === 'phone')?.value ?? '0900010001';
      const child = newPatient(body.name.family.trim(), body.name.given, body.gender, body.birthDate, guardianPhone);
      const link: MockProfileLink = {
        profileId: `link-child-${++linkSeq}`,
        accountSub: me.sub,
        patientId: child.id!,
        relationship: 'guardian',
        scope: 'full',
        status: 'active',
        expiresAt: null,
      };
      profileLinks.push(link);
      return HttpResponse.json(
        {
          profileId: link.profileId,
          patientId: child.id!,
          displayName: fullName,
          relationship: link.relationship,
          scope: link.scope,
          expiresAt: null,
        },
        { status: 201 },
      );
    }),
  ),

  // C24: request OTP link to adult relative (never discloses whether record exists)
  http.post(
    '/api/v1/me/profile-links',
    authed(async ({ request, me }) => {
      if (!me.roles.includes('patient')) return problemJson(request, 403, 'forbidden');
      const body = (await request.json()) as {
        name?: string | { family?: string; given?: string[] };
        birthDate?: string;
        phone?: string;
        email?: string;
        scope?: 'booking' | 'records';
      };
      const fullName =
        typeof body.name === 'string'
          ? body.name.trim()
          : [body.name?.family?.trim() ?? '', ...(body.name?.given ?? []).map((g) => g.trim())]
              .filter(Boolean)
              .join(' ');
      const phoneVal = body.phone?.trim() ?? '';
      const emailVal = body.email?.trim().toLowerCase() ?? '';
      if (
        fullName.split(/\s+/).filter(Boolean).length < 2 ||
        !body.birthDate ||
        !emailVal ||
        !/^[^@\s]+@[^@\s]+\.[^@\s]+$/.test(emailVal) ||
        (body.scope !== 'booking' && body.scope !== 'records')
      ) {
        return problemJson(request, 400, 'validation-failed');
      }
      if (countedLinksFor(me.sub).length >= 10) {
        return problemJson(request, 422, 'profile-limit');
      }
      const today = vnToday();
      const match = db.patients.find(
        (p) =>
          p.birthDate === body.birthDate &&
          strip(patientFullName(p)) === strip(fullName) &&
          (!phoneVal || p.telecom?.some((t) => normalizePhone(t.value ?? '') === normalizePhone(phoneVal))) &&
          (!emailVal || p.telecom?.some((t) => t.system === 'email' && (t.value ?? '').toLowerCase() === emailVal)) &&
          today.diff(dayjs(p.birthDate), 'year') >= 16,
      );
      const requestId = `req-link-${++linkSeq}`;
      pendingLinks.set(requestId, {
        requestId,
        accountSub: me.sub,
        patientId: match?.id,
        scope: body.scope,
        attempts: 0,
      });
      return HttpResponse.json({ requestId });
    }),
  ),

  // C25: confirm relative link with 6-digit OTP (mock accepts 123456 when matched)
  http.post(
    '/api/v1/me/profile-links/:id/confirm',
    authed(async ({ request, params, me }) => {
      if (!me.roles.includes('patient')) return problemJson(request, 403, 'forbidden');
      const pending = pendingLinks.get(params['id'] ?? '');
      if (!pending || pending.accountSub !== me.sub) {
        return problemJson(request, 422, 'otp-invalid');
      }
      const body = (await request.json()) as { otp?: string };
      if (pending.attempts >= 5) return problemJson(request, 429, 'otp-locked');
      if (body.otp?.trim() !== '123456' || !pending.patientId) {
        pending.attempts++;
        if (pending.attempts >= 5) return problemJson(request, 429, 'otp-locked');
        return problemJson(request, 422, 'otp-invalid');
      }
      pendingLinks.delete(pending.requestId);
      const patient = db.patients.find((p) => p.id === pending.patientId)!;
      const link: MockProfileLink = {
        profileId: `link-proxy-${++linkSeq}`,
        accountSub: me.sub,
        patientId: pending.patientId,
        relationship: 'proxy',
        scope: pending.scope,
        status: 'active',
        expiresAt: dayjs().add(12, 'month').toISOString(),
      };
      profileLinks.push(link);
      return HttpResponse.json({
        profileId: link.profileId,
        patientId: link.patientId,
        displayName: patientFullName(patient),
        relationship: link.relationship,
        scope: link.scope,
        expiresAt: link.expiresAt,
      });
    }),
  ),

  // C26: revoke profile link
  http.delete(
    '/api/v1/me/profile-links/:id',
    authed(({ request, params, me }) => {
      const idx = profileLinks.findIndex(
        (l) => l.profileId === params['id'] && (me.roles.includes('nurse') || l.accountSub === me.sub),
      );
      if (idx < 0) return problemJson(request, 404, 'not-found');
      profileLinks[idx]!.status = 'revoked';
      return new HttpResponse(null, { status: 204 });
    }),
  ),

  // C1: self-registration of an account that has no record yet (see 09-api-clinical §2).
  http.post(
    '/api/v1/registration',
    authed(async ({ request, me }) => {
      if (!request.headers.get('Idempotency-Key')) return problemJson(request, 400, 'idempotency-key-required');
      if (registrations.has(me.sub)) return problemJson(request, 409, 'already-registered');
      const body = (await request.json()) as {
        name: { family: string; given: string[] };
        phone: string;
        email?: string;
        gender: Patient['gender'];
        birthDate: string;
        address?: { city?: string; district?: string };
      };
      if (!/^(0|\+84)\d{9}$/.test(body.phone)) return problemJson(request, 400, 'validation-failed');
      if (duplicateOf(body.phone, body.birthDate)) return problemJson(request, 422, 'duplicate-patient-suspected');
      const patient = newPatient(
        body.name.family,
        body.name.given,
        body.gender,
        body.birthDate,
        body.phone,
        body.email,
      );
      patient.address = [{ city: body.address?.city, district: body.address?.district }];
      registrations.set(me.sub, `Patient/${patient.id}`);
      return HttpResponse.json({ patientId: patient.id, mrn: patient.identifier?.[0]?.value }, { status: 201 });
    }),
  ),

  // C27: claim existing record (email-only OTP; phone-only is refused with 400 validation-failed).
  http.post(
    '/api/v1/me/claim-record',
    authed(async ({ request, me }) => {
      if (!me.roles.includes('patient')) return problemJson(request, 403, 'forbidden');
      if (registrations.has(me.sub)) return problemJson(request, 409, 'already-registered');
      const body = (await request.json()) as {
        name?: { family?: string; given?: string[] };
        birthDate?: string;
        email?: string;
        phone?: string;
      };
      const emailVal = body.email?.trim().toLowerCase() ?? '';
      const phoneVal = body.phone?.trim() ?? '';
      if (
        !body.name?.family?.trim() ||
        !body.name?.given?.length ||
        !body.birthDate ||
        !emailVal ||
        !/^[^@\s]+@[^@\s]+\.[^@\s]+$/.test(emailVal)
      ) {
        return problemJson(request, 400, 'validation-failed');
      }
      if (phoneVal && !/^(0|\+84)\d{9}$/.test(phoneVal)) return problemJson(request, 400, 'validation-failed');
      const count = claimAttempts.get(me.sub) ?? 0;
      if (count >= 5) return problemJson(request, 429, 'otp-rate-limited');
      claimAttempts.set(me.sub, count + 1);

      const fullName = strip(`${body.name.family.trim()} ${body.name.given.join(' ').trim()}`);
      const normPhone = phoneVal ? normalizePhone(phoneVal) : '';
      const matches = db.patients.filter((p) => {
        if (p.active === false || p.birthDate !== body.birthDate) return false;
        const pName = strip([p.name?.[0]?.family, ...(p.name?.[0]?.given ?? [])].filter(Boolean).join(' '));
        const pEmail = p.telecom?.find((t) => t.system === 'email')?.value?.toLowerCase();
        const pPhone = p.telecom?.find((t) => t.system === 'phone')?.value;
        return (
          pName === fullName &&
          !!pEmail &&
          pEmail === emailVal &&
          (!normPhone || (!!pPhone && normalizePhone(pPhone) === normPhone))
        );
      });
      openClaims.set(me.sub, {
        patientId: matches.length === 1 ? matches[0]!.id : undefined,
        failures: 0,
        used: false,
      });
      return HttpResponse.json({ status: 'claim-sent' });
    }),
  ),

  // N10: enabled notification channels (default email only).
  http.get(
    '/api/v1/notifications/channels',
    authed(({ request, me }) => {
      if (!me.roles.includes('patient')) return problemJson(request, 403, 'forbidden');
      return HttpResponse.json({ enabledChannels: ['email'] });
    }),
  ),

  // N3: view patient notification preferences.
  http.get(
    '/api/v1/notifications/preferences',
    authed(({ request, me }) => {
      if (!me.roles.includes('patient')) return problemJson(request, 403, 'forbidden');
      const stored = notificationPrefs.get(me.sub);
      if (!stored) return problemJson(request, 404, 'not-found');
      return HttpResponse.json(stored, { headers: { ETag: `W/"${stored.version}"` } });
    }),
  ),

  // N4: save patient notification preferences (optimistic concurrency via If-Match).
  http.put(
    '/api/v1/notifications/preferences',
    authed(async ({ request, me }) => {
      if (!me.roles.includes('patient')) return problemJson(request, 403, 'forbidden');
      const ifMatch = request.headers.get('If-Match');
      if (!ifMatch) return problemJson(request, 428, 'precondition-required');
      const current = notificationPrefs.get(me.sub);
      const expectedVersion = current?.version ?? 0;
      if (ifMatch !== `W/"${expectedVersion}"`) return problemJson(request, 412, 'version-conflict');
      const body = (await request.json()) as {
        channels?: string[];
        locale?: 'vi' | 'en';
        quietHours?: { start: string; end: string };
      };
      if (
        !body.channels?.length ||
        body.channels.some((c) => c !== 'email') ||
        (body.locale !== 'vi' && body.locale !== 'en')
      ) {
        return problemJson(request, 400, 'validation-failed');
      }
      const next = {
        channels: body.channels,
        locale: body.locale,
        ...(body.quietHours ? { quietHours: body.quietHours } : {}),
        version: expectedVersion + 1,
      };
      notificationPrefs.set(me.sub, next);
      return HttpResponse.json(next, { headers: { ETag: `W/"${next.version}"` } });
    }),
  ),

  // C28: verify claim OTP (123456 when matched; identical 422 otp-invalid on wrong OTP or unmatched record).
  http.post(
    '/api/v1/me/claim-record/verify',
    authed(async ({ request, me }) => {
      if (!me.roles.includes('patient')) return problemJson(request, 403, 'forbidden');
      if (registrations.has(me.sub)) return problemJson(request, 409, 'already-registered');
      const body = (await request.json()) as { otp?: string };
      if (!body.otp || !/^\d{6}$/.test(body.otp.trim())) return problemJson(request, 400, 'validation-failed');
      const claim = openClaims.get(me.sub);
      if (!claim || claim.used) return problemJson(request, 422, 'otp-invalid');
      if (claim.failures >= 5) return problemJson(request, 429, 'otp-locked');
      if (!claim.patientId || body.otp.trim() !== '123456') {
        claim.failures += 1;
        if (claim.failures >= 5) return problemJson(request, 429, 'otp-locked');
        return problemJson(request, 422, 'otp-invalid');
      }
      claim.used = true;
      const targetRef = `Patient/${claim.patientId}`;
      const alreadyLinked = claim.patientId === 'p-001' || Array.from(registrations.values()).includes(targetRef);
      if (alreadyLinked) return problemJson(request, 409, 'record-already-linked');
      registrations.set(me.sub, targetRef);
      return HttpResponse.json({ status: 'linked', patientId: claim.patientId });
    }),
  ),

  // C3: a nurse creates a record for a patient who has no account. After an in-person check the nurse may override a
  // suspected duplicate with ?forceCreate=true and an X-Duplicate-Override-Reason of 10 to 200 characters.
  http.post(
    '/fhir/Patient',
    authed(async ({ request, me }) => {
      if (!me.roles.includes('nurse')) return outcome(request, 403, 'forbidden');
      const force = new URL(request.url).searchParams.get('forceCreate') === 'true';
      const reason = request.headers.get('X-Duplicate-Override-Reason')?.trim() ?? '';
      if (force && (reason.length < 10 || reason.length > 200)) return outcome(request, 400, 'validation-failed');
      const body = (await request.json()) as Patient;
      const phone = body.telecom?.find((t) => t.system === 'phone')?.value ?? '';
      if (!force && duplicateOf(phone, body.birthDate ?? '')) {
        return outcome(request, 422, 'duplicate-patient-suspected');
      }
      const email = body.telecom?.find((t) => t.system === 'email')?.value;
      const patient = newPatient(
        body.name?.[0]?.family ?? '',
        body.name?.[0]?.given ?? [],
        body.gender,
        body.birthDate ?? '',
        phone,
        email,
      );
      patient.address = body.address;
      return withEtag(patient, 201);
    }),
  ),

  // C5: a patient edits own telecom and address only; locked fields are 403, an old version is 412.
  http.put(
    '/fhir/Patient/:id',
    authed(async ({ request, params, me }) => {
      const current = db.patients.find((x) => x.id === params['id']);
      if (!current) return outcome(request, 404, 'not-found');
      const isNurse = me.roles.includes('nurse');
      if (!isNurse && me.fhirUser !== `Patient/${current.id}` && registrations.get(me.sub) !== `Patient/${current.id}`)
        return outcome(request, 404, 'not-found');
      if (!request.headers.get('If-Match')) return outcome(request, 428, 'precondition-required');
      if (request.headers.get('If-Match') !== `W/"${current.meta?.versionId}"`)
        return outcome(request, 412, 'version-conflict');
      const body = (await request.json()) as Patient;
      const same = (a: unknown, b: unknown) => JSON.stringify(a) === JSON.stringify(b);
      if (
        !isNurse &&
        (!same(body.name, current.name) ||
          body.birthDate !== current.birthDate ||
          body.gender !== current.gender ||
          !same(body.identifier, current.identifier))
      )
        return outcome(request, 403, 'forbidden');

      const incomingCccd = body.identifier?.find((i) => i.system === CCCD_SYSTEM);
      let nextIdentifier = body.identifier;
      if (incomingCccd && !isMaskedCccd(incomingCccd.value)) {
        if (!isNurse) return outcome(request, 403, 'forbidden');
        const num = incomingCccd.value?.trim() ?? '';
        if (!isValidCccdFormat(num)) return outcome(request, 400, 'validation-failed');
        const consented = incomingCccd.extension?.some((e) => e.url === CCCD_CONSENT_URL && e.valueBoolean === true);
        if (!consented) return outcome(request, 400, 'validation-failed');
        const mismatch = checkCccdMismatch(num, current);
        if (mismatch?.hasMismatch) {
          const reasonExt = incomingCccd.extension?.find((e) => e.url === CCCD_REASON_URL)?.valueString?.trim() ?? '';
          if (reasonExt.length < CCCD_REASON_MIN || reasonExt.length > CCCD_REASON_MAX) {
            return outcome(request, 400, 'validation-failed');
          }
        }
        for (const [pid, existing] of nationalIds.entries()) {
          if (pid !== current.id && existing === num) {
            return outcome(request, 422, 'duplicate-patient-suspected');
          }
        }
        nationalIds.set(current.id!, num);
        nextIdentifier = [
          ...(body.identifier ?? []).filter((i) => i.system !== CCCD_SYSTEM),
          { system: CCCD_SYSTEM, value: maskCccd(num) },
        ];
      }

      Object.assign(current, body, {
        identifier: nextIdentifier,
        meta: { versionId: String(Number(current.meta?.versionId ?? '1') + 1) },
      });
      return withEtag(current);
    }),
  ),

  http.get(
    '/fhir/PractitionerRole',
    authed(({ request }) => {
      const specialty = new URL(request.url).searchParams.get('specialty');
      const roles = db.roles.filter((r) => !specialty || r.specialty?.[0]?.coding?.[0]?.code === specialty);
      const ids = new Set(roles.map((r) => r.practitioner?.reference));
      return HttpResponse.json(bundle([...roles, ...db.practitioners.filter((p) => ids.has(`Practitioner/${p.id}`))]));
    }),
  ),

  http.get(
    '/fhir/Practitioner',
    authed(() => HttpResponse.json(bundle(db.practitioners))),
  ),

  http.post(
    '/fhir/Practitioner',
    authed(async ({ request, me }) => {
      if (!me.roles.includes('admin')) return outcome(request, 403, 'forbidden');
      const body = (await request.json()) as Practitioner;
      const staffCode = body.identifier?.find((i) => i.system === 'urn:shp:practitioner')?.value ?? '';
      if (!/^NV-\d{4}$/.test(staffCode) || !body.name?.[0]?.text?.trim()) {
        return outcome(request, 400, 'validation-failed');
      }
      const taken = db.practitioners.some(
        (p) => p.identifier?.find((i) => i.system === 'urn:shp:practitioner')?.value === staffCode,
      );
      if (taken) return outcome(request, 400, 'validation-failed');
      const created: Practitioner = {
        ...body,
        resourceType: 'Practitioner',
        id: `pr-new-${++staffSeq}`,
        meta: { versionId: '1', lastUpdated: new Date().toISOString() },
      };
      db.practitioners.push(created);
      return withEtag(created, 201);
    }),
  ),

  http.post(
    '/fhir/PractitionerRole',
    authed(async ({ request, me }) => {
      if (!me.roles.includes('admin')) return outcome(request, 403, 'forbidden');
      const body = (await request.json()) as PractitionerRole;
      const pracRef = body.practitioner?.reference;
      if (!pracRef || !db.practitioners.some((p) => `Practitioner/${p.id}` === pracRef)) {
        return outcome(request, 400, 'validation-failed');
      }
      const created: PractitionerRole = {
        ...body,
        resourceType: 'PractitionerRole',
        id: `role-new-${++staffSeq}`,
        meta: { versionId: '1', lastUpdated: new Date().toISOString() },
      };
      db.roles.push(created);
      return withEtag(created, 201);
    }),
  ),

  http.get(
    '/api/v1/admin/users',
    authed(({ request, me }) => {
      if (!me.roles.includes('admin')) return problemJson(request, 403, 'forbidden');
      return HttpResponse.json({ items: adminAccounts, nextPageToken: null });
    }),
  ),

  http.post(
    '/api/v1/admin/users',
    authed(async ({ request, me }) => {
      if (!me.roles.includes('admin')) return problemJson(request, 403, 'forbidden');
      const body = (await request.json()) as {
        subject?: string;
        fhirUser?: string;
        roles?: string[];
        username?: string;
        email?: string;
        password?: string;
        firstName?: string;
        lastName?: string;
        requireTotp?: boolean;
      };
      if (!body.fhirUser || !body.roles?.length) return problemJson(request, 400, 'validation-failed');
      const subject = body.subject ?? `kc-user-${++staffSeq}`;
      const nowIso = new Date().toISOString();
      const fullName = [body.lastName, body.firstName].filter(Boolean).join(' ').trim() || undefined;
      const created: AdminUserAccount = {
        subject,
        fhirUser: body.fhirUser,
        roles: body.roles,
        disabled: false,
        version: 1,
        username: body.username ?? null,
        email: body.email ?? null,
        displayName: fullName ?? null,
        totpConfigured: false,
        requireTotp: body.requireTotp ?? true,
        createdAt: nowIso,
        updatedAt: nowIso,
      };
      adminAccounts = [created, ...adminAccounts];
      return HttpResponse.json(created, { status: 201, headers: { ETag: 'W/"1"' } });
    }),
  ),

  http.put(
    '/api/v1/admin/users/:subject',
    authed(async ({ request, params, me }) => {
      if (!me.roles.includes('admin')) return problemJson(request, 403, 'forbidden');
      const idx = adminAccounts.findIndex((a) => a.subject === params['subject']);
      const existing = idx >= 0 ? adminAccounts[idx] : undefined;
      if (!existing) return problemJson(request, 404, 'not-found');
      const ifMatch = request.headers.get('If-Match');
      if (!ifMatch) return problemJson(request, 428, 'precondition-required');
      if (ifMatch !== `W/"${existing.version}"`) return problemJson(request, 412, 'version-conflict');
      const body = (await request.json()) as { disabled?: boolean; resetTotp?: boolean };
      const nextVersion = existing.version + 1;
      const updated: AdminUserAccount = {
        ...existing,
        disabled: typeof body.disabled === 'boolean' ? body.disabled : existing.disabled,
        totpConfigured: body.resetTotp ? false : existing.totpConfigured,
        requireTotp: body.resetTotp ? true : existing.requireTotp,
        version: nextVersion,
        updatedAt: new Date().toISOString(),
      };
      adminAccounts = adminAccounts.map((item, i) => (i === idx ? updated : item));
      return HttpResponse.json(updated, { headers: { ETag: `W/"${nextVersion}"` } });
    }),
  ),

  http.get(
    '/fhir/Schedule',
    authed(({ request, me }) => {
      if (!canReadSchedule(me)) return outcome(request, 403, 'forbidden');
      const qs = new URL(request.url).searchParams;
      const actorRaw = qs.get('actor');
      let actor = actorRaw ? (actorRaw.startsWith('Practitioner/') ? actorRaw : `Practitioner/${actorRaw}`) : null;
      if (isDoctorOnly(me)) {
        if (actor && actor !== me.fhirUser) return outcome(request, 403, 'forbidden');
        actor = me.fhirUser ?? '__none__';
      }
      const specRaw = qs.get('specialty');
      const specialty = specRaw ? specRaw.split('|').pop()?.toLowerCase() : null;
      const activeRaw = qs.get('active');
      const list = db.schedules.filter(
        (s) =>
          (!actor || s.actor?.[0]?.reference === actor) &&
          (!specialty || s.specialty?.[0]?.coding?.[0]?.code?.toLowerCase() === specialty) &&
          (activeRaw === null || String(!!s.active) === activeRaw),
      );
      return HttpResponse.json(bundle(list));
    }),
  ),

  http.get(
    '/fhir/Schedule/:id',
    authed(({ request, params, me }) => {
      if (!canReadSchedule(me)) return outcome(request, 403, 'forbidden');
      const s = db.schedules.find((x) => x.id === params['id']);
      if (!s) return outcome(request, 404, 'not-found');
      if (isDoctorOnly(me) && s.actor?.[0]?.reference !== me.fhirUser) return outcome(request, 403, 'forbidden');
      return withEtag(s);
    }),
  ),

  http.post(
    '/fhir/Schedule',
    authed(async ({ request, me }) => {
      if (!canManageSchedule(me)) return outcome(request, 403, 'forbidden');
      const body = (await request.json()) as Partial<Schedule>;
      if (body.actor?.length !== 1) return outcome(request, 400, 'validation-failed');
      const actorRef = body.actor[0]?.reference;
      const specCode = body.specialty?.[0]?.coding?.[0]?.code?.trim().toLowerCase();
      if (!actorRef || !specCode || !SPECIALTIES.some((sp) => sp.code === specCode)) {
        return outcome(request, 400, 'validation-failed');
      }
      const hasRole = db.roles.some(
        (r) =>
          r.active !== false &&
          r.practitioner?.reference === actorRef &&
          r.specialty?.[0]?.coding?.[0]?.code === specCode,
      );
      if (!hasRole) return outcome(request, 400, 'validation-failed');
      const comment = body.comment?.trim();
      if (comment && comment.length > MAX_COMMENT_LENGTH) return outcome(request, 400, 'validation-failed');

      const duplicate = db.schedules.some(
        (s) => s.active && s.actor?.[0]?.reference === actorRef && s.specialty?.[0]?.coding?.[0]?.code === specCode,
      );
      if (duplicate) return outcome(request, 409, 'invalid-state-transition');

      const practitioner = db.practitioners.find((p) => `Practitioner/${p.id}` === actorRef);
      const displayName =
        body.actor[0]?.display ??
        (practitioner
          ? [
              ...(practitioner.name?.[0]?.prefix ?? []),
              practitioner.name?.[0]?.family,
              ...(practitioner.name?.[0]?.given ?? []),
            ]
              .filter(Boolean)
              .join(' ')
          : actorRef);
      const now = dayjs().startOf('day');
      const created: Schedule = {
        resourceType: 'Schedule',
        id: `sch-new-${++scheduleSeq}`,
        meta: { versionId: '1', lastUpdated: new Date().toISOString() },
        active: typeof body.active === 'boolean' ? body.active : true,
        actor: [{ reference: actorRef, display: displayName }],
        specialty: body.specialty,
        planningHorizon: {
          start: now.toISOString(),
          end: now.add(30, 'day').hour(23).minute(59).second(59).toISOString(),
        },
        ...(comment ? { comment } : {}),
      };
      db.schedules.push(created);
      db.templates[created.id!] = [];
      return withEtag(created, 201);
    }),
  ),

  http.put(
    '/fhir/Schedule/:id',
    authed(async ({ request, params, me }) => {
      if (!canManageSchedule(me)) return outcome(request, 403, 'forbidden');
      const idx = db.schedules.findIndex((x) => x.id === params['id']);
      const existing = idx >= 0 ? db.schedules[idx] : undefined;
      if (!existing) return outcome(request, 404, 'not-found');
      const ifMatch = request.headers.get('If-Match');
      if (!ifMatch) return outcome(request, 428, 'precondition-required');
      if (ifMatch !== `W/"${existing.meta?.versionId ?? '1'}"`) return outcome(request, 412, 'version-conflict');

      const body = (await request.json()) as Partial<Schedule>;
      if (typeof body.active !== 'boolean') return outcome(request, 400, 'validation-failed');
      const existingActor = existing.actor?.[0]?.reference;
      const existingSpec = existing.specialty?.[0]?.coding?.[0]?.code;
      if (
        body.actor?.length !== 1 ||
        body.actor[0]?.reference !== existingActor ||
        body.specialty?.[0]?.coding?.[0]?.code !== existingSpec
      ) {
        return outcome(request, 400, 'validation-failed');
      }
      const comment = body.comment?.trim();
      if (comment && comment.length > MAX_COMMENT_LENGTH) return outcome(request, 400, 'validation-failed');
      if (body.active) {
        const dup = db.schedules.some(
          (s) =>
            s.id !== existing.id &&
            s.active &&
            s.actor?.[0]?.reference === existingActor &&
            s.specialty?.[0]?.coding?.[0]?.code === existingSpec,
        );
        if (dup) return outcome(request, 409, 'invalid-state-transition');
      }

      const nextVersion = String(Number(existing.meta?.versionId ?? '1') + 1);
      const updated: Schedule = {
        ...existing,
        meta: { versionId: nextVersion, lastUpdated: new Date().toISOString() },
        active: body.active,
        ...(comment ? { comment } : {}),
      };
      if (!comment) delete updated.comment;
      db.schedules[idx] = updated;
      return withEtag(updated);
    }),
  ),

  http.get(
    '/api/v1/scheduling/schedules/:id/templates',
    authed(({ request, params, me }) => {
      if (!canReadSchedule(me)) return problemJson(request, 403, 'forbidden');
      const s = db.schedules.find((x) => x.id === params['id']);
      if (!s) return problemJson(request, 404, 'not-found');
      if (isDoctorOnly(me) && s.actor?.[0]?.reference !== me.fhirUser) return problemJson(request, 403, 'forbidden');
      return HttpResponse.json(
        { templates: db.templates[s.id!] ?? [] },
        { headers: { ETag: `W/"${s.meta?.versionId ?? '1'}"` } },
      );
    }),
  ),

  http.put(
    '/api/v1/scheduling/schedules/:id/templates',
    authed(async ({ request, params, me }) => {
      if (!canManageSchedule(me)) return problemJson(request, 403, 'forbidden');
      const idx = db.schedules.findIndex((x) => x.id === params['id']);
      const existing = idx >= 0 ? db.schedules[idx] : undefined;
      if (!existing) return problemJson(request, 404, 'not-found');
      const ifMatch = request.headers.get('If-Match');
      if (!ifMatch) return problemJson(request, 428, 'precondition-required');
      if (ifMatch !== `W/"${existing.meta?.versionId ?? '1'}"`) return problemJson(request, 412, 'version-conflict');

      const body = (await request.json()) as { templates?: ScheduleTemplateInput[] };
      if (!Array.isArray(body?.templates)) return problemJson(request, 400, 'validation-failed');
      const drafts: TemplateRowDraft[] = body.templates.map((item, i) => ({
        key: String(i),
        weekday: String(item.weekday ?? ''),
        startTime: String(item.startTime ?? ''),
        endTime: String(item.endTime ?? ''),
        slotMinutes: String(item.slotMinutes ?? ''),
        validFrom: String(item.validFrom ?? ''),
        validTo: item.validTo ? String(item.validTo) : '',
      }));
      if (hasTemplateErrors(validateTemplateRows(drafts))) return problemJson(request, 400, 'validation-failed');

      const nextVersion = String(Number(existing.meta?.versionId ?? '1') + 1);
      db.schedules[idx] = { ...existing, meta: { versionId: nextVersion, lastUpdated: new Date().toISOString() } };
      const saved = body.templates.map((t, i) => ({
        id: `tpl-${existing.id}-${++scheduleSeq}-${i}`,
        weekday: t.weekday,
        startTime: t.startTime,
        endTime: t.endTime,
        slotMinutes: t.slotMinutes,
        validFrom: t.validFrom,
        validTo: t.validTo ?? null,
      }));
      db.templates[existing.id!] = saved;
      return HttpResponse.json(
        { templates: saved, affectedFutureSlots: 0 },
        { headers: { ETag: `W/"${nextVersion}"` } },
      );
    }),
  ),

  http.get(
    '/fhir/Slot',
    authed(({ request, me }) => {
      const qs = new URL(request.url).searchParams;
      const specialty = qs.get('specialty');
      const practitioner = qs.get('practitioner')?.replace('Practitioner/', '');
      const isPatient = me.roles.includes('patient');
      const status = isPatient ? 'free' : qs.get('status');
      const slots = db.slots.filter(
        (s) =>
          (!specialty || s.serviceType?.[0]?.coding?.[0]?.code === specialty) &&
          (!practitioner || s.schedule.reference === `Schedule/sch-${practitioner}`) &&
          (!status || status.split(',').includes(s.status)) &&
          inRange(s.start, qs.getAll('start')) &&
          (!isPatient || dayjs(s.start).isAfter(dayjs())),
      );
      const sorted = [...slots].sort((a, b) => a.start.localeCompare(b.start));
      const count = Math.min(Number(qs.get('_count') ?? 20), 100);
      const offset = Number(qs.get('_page_token') ?? 0);
      const result = bundle(sorted.slice(offset, offset + count));
      if (offset + count < sorted.length) {
        const next = new URL(request.url);
        next.searchParams.set('_page_token', String(offset + count));
        result.link = [{ relation: 'next', url: next.toString() }];
      }
      return HttpResponse.json(result);
    }),
  ),

  http.post(
    '/api/v1/scheduling/schedules/:id/slots\\:generate',
    authed(async ({ request, params, me }) => {
      if (!canManageSchedule(me)) return problemJson(request, 403, 'forbidden');
      const schedule = db.schedules.find((x) => x.id === params['id']);
      if (!schedule) return problemJson(request, 404, 'not-found');
      if (!schedule.active) return problemJson(request, 422, 'schedule-inactive');
      const body = (await request.json()) as { from?: string; to?: string };
      const from = dayjs(body.from);
      const to = dayjs(body.to);
      const today = dayjs().startOf('day');
      if (
        !from.isValid() ||
        !to.isValid() ||
        from.isBefore(today) ||
        to.isBefore(from) ||
        to.diff(from, 'day') >= 31 ||
        to.isAfter(today.add(30, 'day'))
      ) {
        return problemJson(request, 400, 'validation-failed');
      }
      const pid = schedule.actor?.[0]?.reference?.replace('Practitioner/', '') ?? '';
      const specialty = schedule.specialty?.[0]?.coding?.[0]?.code;
      let created = 0;
      let skippedExisting = 0;
      for (let d = from; !d.isAfter(to, 'day'); d = d.add(1, 'day')) {
        for (const [h, m] of [
          [8, 0],
          [8, 30],
        ] as const) {
          const start = d.hour(h).minute(m).second(0).millisecond(0);
          const id = `s-${pid}-${start.format('YYYYMMDDHHmm')}`;
          if (db.slots.some((s) => s.id === id)) {
            skippedExisting++;
            continue;
          }
          db.slots.push({
            resourceType: 'Slot',
            id,
            schedule: { reference: `Schedule/${schedule.id}`, display: schedule.actor?.[0]?.display },
            serviceType: [{ coding: [{ code: specialty }] }],
            status: 'free',
            start: start.format(),
            end: start.add(30, 'minute').format(),
            meta: { versionId: '1' },
          });
          created++;
        }
      }
      return HttpResponse.json({ created, skippedExisting });
    }),
  ),

  http.post(
    '/fhir/Slot/:id/$block',
    authed(async ({ request, params, me }) => {
      const slot = db.slots.find((s) => s.id === params['id']);
      if (!slot) return outcome(request, 404, 'not-found');
      const schedule = db.schedules.find((sch) => `Schedule/${sch.id}` === slot.schedule?.reference);
      const canBlockOwn = me.roles.includes('doctor') && schedule?.actor?.[0]?.reference === me.fhirUser;
      if (!canManageSchedule(me) && !canBlockOwn) return outcome(request, 403, 'forbidden');
      const ifMatch = request.headers.get('If-Match');
      if (!ifMatch) return outcome(request, 428, 'precondition-required');
      if (ifMatch !== `W/"${slot.meta?.versionId ?? '1'}"`) return outcome(request, 412, 'version-conflict');
      const body = (await request.json()) as { reason?: string };
      const reason = body.reason?.trim() ?? '';
      if (reason.length < 1 || reason.length > 200) return outcome(request, 400, 'validation-failed');
      const doctorOnly = isDoctorOnly(me);
      if (doctorOnly && reason.startsWith('Nghỉ phép đã duyệt:')) {
        return outcome(request, 400, 'validation-failed');
      }
      if (slot.status === 'busy') return outcome(request, 409, 'slot-has-appointment');
      if (slot.status !== 'free') return outcome(request, 409, 'invalid-state-transition');
      if (doctorOnly) {
        if (!slot.start || dayjs(slot.start).diff(dayjs(), 'minute') < 240) {
          return outcome(request, 422, 'cancellation-too-late');
        }
        const vnDay = dayjs(slot.start).tz(VN_TIMEZONE).format('YYYY-MM-DD');
        const quickToday = db.slots.filter(
          (s) =>
            s.schedule?.reference === slot.schedule?.reference &&
            s.status === 'busy-unavailable' &&
            Boolean(s.start) &&
            dayjs(s.start).tz(VN_TIMEZONE).format('YYYY-MM-DD') === vnDay &&
            !(s.comment ?? '').startsWith('Nghỉ phép đã duyệt:'),
        ).length;
        if (quickToday >= 2) {
          return outcome(request, 422, 'outside-booking-window');
        }
      }
      slot.status = 'busy-unavailable';
      slot.comment = reason;
      slot.meta = { versionId: String(Number(slot.meta?.versionId ?? '1') + 1) };
      return withEtag(slot);
    }),
  ),

  http.post(
    '/fhir/Slot/:id/$unblock',
    authed(({ request, params, me }) => {
      const slot = db.slots.find((s) => s.id === params['id']);
      if (!slot) return outcome(request, 404, 'not-found');
      const schedule = db.schedules.find((sch) => `Schedule/${sch.id}` === slot.schedule?.reference);
      const canBlockOwn = me.roles.includes('doctor') && schedule?.actor?.[0]?.reference === me.fhirUser;
      if (!canManageSchedule(me) && !canBlockOwn) return outcome(request, 403, 'forbidden');
      const ifMatch = request.headers.get('If-Match');
      if (!ifMatch) return outcome(request, 428, 'precondition-required');
      if (ifMatch !== `W/"${slot.meta?.versionId ?? '1'}"`) return outcome(request, 412, 'version-conflict');
      if (slot.status !== 'busy-unavailable') return outcome(request, 409, 'invalid-state-transition');
      if (isDoctorOnly(me)) {
        if (!slot.start || dayjs(slot.start).diff(dayjs(), 'minute') < 240) {
          return outcome(request, 422, 'cancellation-too-late');
        }
        if ((slot.comment ?? '').startsWith('Nghỉ phép đã duyệt:')) {
          return outcome(request, 409, 'invalid-state-transition');
        }
      }
      slot.status = 'free';
      delete slot.comment;
      slot.meta = { versionId: String(Number(slot.meta?.versionId ?? '1') + 1) };
      return withEtag(slot);
    }),
  ),

  http.get(
    '/api/v1/scheduling/leave-requests',
    authed(({ request, me }) => {
      if (!canReadSchedule(me)) return problemJson(request, 403, 'forbidden');
      const url = new URL(request.url);
      const status = url.searchParams.get('status')?.trim() || undefined;
      let practitionerId =
        url.searchParams
          .get('practitionerId')
          ?.replace(/^Practitioner\//, '')
          .trim() || undefined;
      if (isDoctorOnly(me)) {
        const ownId = me.fhirUser?.replace(/^Practitioner\//, '');
        if (!ownId) return problemJson(request, 403, 'forbidden');
        if (practitionerId && practitionerId !== ownId) return problemJson(request, 403, 'forbidden');
        practitionerId = ownId;
      }
      const items = db.leaveRequests
        .filter((r) => (!status || r.status === status) && (!practitionerId || r.practitionerId === practitionerId))
        .map((r) => enrichLeaveImpact(r))
        .sort((a, b) => {
          const pa = a.status === 'pending' ? 0 : 1;
          const pb = b.status === 'pending' ? 0 : 1;
          if (pa !== pb) return pa - pb;
          return a.fromDate.localeCompare(b.fromDate) || b.createdAt.localeCompare(a.createdAt);
        });
      return HttpResponse.json({ items });
    }),
  ),

  http.post(
    '/api/v1/scheduling/schedules/:id/leave-requests',
    authed(async ({ request, params, me }) => {
      const schedule = db.schedules.find((s) => s.id === params['id']);
      if (!schedule) return problemJson(request, 404, 'not-found');
      const canSubmitOwn = me.roles.includes('doctor') && schedule.actor?.[0]?.reference === me.fhirUser;
      if (!canManageSchedule(me) && !canSubmitOwn) return problemJson(request, 403, 'forbidden');
      if (schedule.active === false) return problemJson(request, 409, 'invalid-state-transition');

      const body = (await request.json()) as {
        fromDate?: string;
        toDate?: string;
        shift?: LeaveShift;
        reason?: string;
      };
      const fromDate = body.fromDate?.trim() ?? '';
      const toDate = body.toDate?.trim() ?? '';
      const shift = body.shift;
      const reason = body.reason?.trim() ?? '';
      if (
        !/^\d{4}-\d{2}-\d{2}$/.test(fromDate) ||
        !/^\d{4}-\d{2}-\d{2}$/.test(toDate) ||
        toDate < fromDate ||
        !shift ||
        !['all', 'morning', 'afternoon'].includes(shift) ||
        reason.length < 1 ||
        reason.length > 300
      ) {
        return problemJson(request, 400, 'validation-failed');
      }

      const todayVn = vnToday();
      const minDate = todayVn.add(1, 'day').format('YYYY-MM-DD');
      const maxHorizon = todayVn.add(90, 'day').format('YYYY-MM-DD');
      const spanDays = dayjs(toDate).diff(dayjs(fromDate), 'day') + 1;
      if (fromDate < minDate || spanDays > 30 || toDate > maxHorizon) {
        return problemJson(request, 422, 'outside-booking-window');
      }

      const practitionerId = schedule.actor?.[0]?.reference?.replace(/^Practitioner\//, '') ?? '';
      const overlapping = db.leaveRequests.some(
        (r) =>
          r.practitionerId === practitionerId &&
          r.status === 'pending' &&
          r.fromDate <= toDate &&
          r.toDate >= fromDate &&
          (r.shift === 'all' || shift === 'all' || r.shift === shift),
      );
      if (overlapping) return problemJson(request, 409, 'invalid-state-transition');

      const created: LeaveRequest = enrichLeaveImpact({
        id: `lr-${++scheduleSeq}-${Date.now()}`,
        versionId: 1,
        scheduleId: schedule.id!,
        practitionerId,
        practitionerDisplay: schedule.actor?.[0]?.display ?? null,
        specialty: schedule.specialty?.[0]?.coding?.[0]?.code ?? 'general',
        fromDate,
        toDate,
        shift,
        reason,
        status: 'pending',
        requestedBy: me.sub,
        createdAt: new Date().toISOString(),
        reviewedBy: null,
        reviewedByRole: null,
        reviewedAt: null,
        reviewNote: null,
        blockedSlotsCount: 0,
        freeSlotsCount: 0,
        bookedConflictCount: 0,
      });
      db.leaveRequests.unshift(created);
      return HttpResponse.json(created, { status: 201 });
    }),
  ),

  http.post(
    '/api/v1/scheduling/leave-requests/:id/cancel',
    authed(({ request, params, me }) => {
      const idx = db.leaveRequests.findIndex((r) => r.id === params['id']);
      const existing = idx >= 0 ? db.leaveRequests[idx] : undefined;
      if (!existing) {
        if (!canManageSchedule(me) && !me.roles.includes('doctor')) return problemJson(request, 403, 'forbidden');
        return problemJson(request, 404, 'not-found');
      }
      const canCancelOwn = me.roles.includes('doctor') && `Practitioner/${existing.practitionerId}` === me.fhirUser;
      if (!canManageSchedule(me) && !canCancelOwn) return problemJson(request, 403, 'forbidden');
      if (existing.status !== 'pending') return problemJson(request, 409, 'invalid-state-transition');
      const updated: LeaveRequest = enrichLeaveImpact({
        ...existing,
        versionId: existing.versionId + 1,
        status: 'cancelled',
      });
      db.leaveRequests[idx] = updated;
      return HttpResponse.json(updated);
    }),
  ),

  http.post(
    '/api/v1/scheduling/leave-requests/:id/review',
    authed(async ({ request, params, me }) => {
      if (!canManageSchedule(me)) return problemJson(request, 403, 'forbidden');
      const idx = db.leaveRequests.findIndex((r) => r.id === params['id']);
      const existing = idx >= 0 ? db.leaveRequests[idx] : undefined;
      if (!existing) return problemJson(request, 404, 'not-found');
      if (existing.status !== 'pending') return problemJson(request, 409, 'invalid-state-transition');

      const body = (await request.json()) as { decision?: string; note?: string };
      const decision = body.decision?.trim();
      const note = body.note?.trim() ?? '';
      if (decision !== 'approved' && decision !== 'rejected') {
        return problemJson(request, 400, 'validation-failed');
      }
      if (decision === 'rejected' && note.length < 1) {
        return problemJson(request, 400, 'validation-failed');
      }
      if (note.length > 300) return problemJson(request, 400, 'validation-failed');

      let blockedCount = 0;
      if (decision === 'approved') {
        const blockComment = `Nghỉ phép đã duyệt: ${existing.reason}`.slice(0, 200);
        for (const slot of matchingLeaveSlots(
          existing.scheduleId,
          existing.fromDate,
          existing.toDate,
          existing.shift,
        )) {
          if (slot.status === 'free') {
            slot.status = 'busy-unavailable';
            slot.comment = blockComment;
            slot.meta = { versionId: String(Number(slot.meta?.versionId ?? '1') + 1) };
            blockedCount += 1;
          }
        }
      }

      const updated: LeaveRequest = enrichLeaveImpact({
        ...existing,
        versionId: existing.versionId + 1,
        status: decision,
        reviewedBy: me.sub,
        reviewedByRole: me.roles.includes('admin') ? 'admin' : 'nurse',
        reviewedAt: new Date().toISOString(),
        reviewNote: note || null,
        blockedSlotsCount: blockedCount,
      });
      db.leaveRequests[idx] = updated;
      return HttpResponse.json(updated);
    }),
  ),

  http.post(
    '/fhir/Appointment/$book',
    authed(async ({ request, me }) => {
      const key = request.headers.get('Idempotency-Key');
      if (!key) return outcome(request, 428, 'idempotency-key-required');
      const raw = await request.text();
      const seen = idempotency.get(key);
      if (seen) {
        if (seen.body !== raw) return outcome(request, 422, 'idempotency-key-reused');
        return withEtag(
          db.appointments.find((a) => a.id === seen.appointmentId)!,
          200,
        );
      }
      const params = JSON.parse(raw) as Parameters;
      const get = (n: string) => params.parameter?.find((p) => p.name === n);
      const slotId = get('slot')?.valueReference?.reference?.replace('Slot/', '');
      const patient = get('patient')?.valueReference?.reference;
      if (!me.roles.includes('patient') && !me.roles.includes('nurse')) return outcome(request, 403, 'forbidden');
      const allowedLinked = activeLinksFor(me.sub).some((l) => `Patient/${l.patientId}` === patient);
      if (me.roles.includes('patient') && patient !== me.fhirUser && !allowedLinked) {
        return outcome(request, 403, 'forbidden');
      }
      const slot = db.slots.find((s) => s.id === slotId);
      if (!slot || !patient) return outcome(request, 404, 'not-found');
      if (slot.status !== 'free' || dayjs(slot.start).isBefore(dayjs())) {
        const slotSpecialty = slot.serviceType?.[0]?.coding?.[0]?.code;
        const byStart = (a: (typeof db.slots)[number], b: (typeof db.slots)[number]) => a.start.localeCompare(b.start);
        const sameDoctor = db.slots
          .filter(
            (s) =>
              s.id !== slot.id &&
              s.schedule.reference === slot.schedule.reference &&
              s.status === 'free' &&
              dayjs(s.start).isAfter(dayjs()),
          )
          .sort(byStart);
        const sameSpecialty = db.slots
          .filter(
            (s) =>
              s.id !== slot.id &&
              s.schedule.reference !== slot.schedule.reference &&
              s.serviceType?.[0]?.coding?.[0]?.code === slotSpecialty &&
              s.status === 'free' &&
              dayjs(s.start).isAfter(dayjs()),
          )
          .sort(byStart);
        const suggestions = [...sameDoctor, ...sameSpecialty].slice(0, 3);
        return outcome(
          request,
          409,
          'slot-unavailable',
          suggestions.length > 0
            ? {
                extension: [
                  {
                    url: 'https://shp.example.org/fhir/StructureDefinition/suggested-slots',
                    extension: suggestions.map((s) => ({
                      url: 'slot',
                      extension: [
                        { url: 'reference', valueReference: { reference: `Slot/${s.id}` } },
                        {
                          url: 'practitioner',
                          valueReference: {
                            reference: `Practitioner/${s.schedule.reference?.replace('Schedule/sch-', '') ?? ''}`,
                          },
                        },
                        { url: 'start', valueInstant: s.start },
                        { url: 'end', valueInstant: s.end },
                      ],
                    })),
                  },
                ],
              }
            : {},
        );
      }
      if (dayjs(slot.start).isAfter(dayjs().add(30, 'day'))) return outcome(request, 422, 'outside-booking-window');
      const future = db.appointments.filter(
        (a) => isFutureBooked(a) && a.participant?.some((p) => p.actor?.reference === patient),
      );
      if (future.length >= 3) return outcome(request, 422, 'max-future-appointments');

      slot.status = 'busy';
      const pid = slot.schedule.reference?.replace('Schedule/sch-', '') ?? '';
      const patientRes = db.patients.find((p) => `Patient/${p.id}` === patient);
      const appt: Appointment = {
        resourceType: 'Appointment',
        id: `a-${Date.now().toString(36)}-${++apptSeq}`,
        meta: { versionId: '1' },
        status: 'booked',
        start: slot.start,
        end: slot.end,
        slot: [{ reference: `Slot/${slot.id}` }],
        serviceType: slot.serviceType,
        description: get('comment')?.valueString,
        participant: [
          {
            actor: {
              reference: patient,
              display: patientRes ? `${patientRes.name?.[0]?.family} ${patientRes.name?.[0]?.given?.[0]}` : '',
            },
            status: 'accepted',
          },
          { actor: { reference: `Practitioner/${pid}`, display: slot.schedule.display }, status: 'accepted' },
        ],
      };
      db.appointments.push(appt);
      idempotency.set(key, { body: raw, appointmentId: appt.id! });
      return withEtag(appt, 201);
    }),
  ),

  http.get(
    '/fhir/Appointment',
    authed(({ request, me }) => {
      const qs = new URL(request.url).searchParams;
      const rawPatient = qs.get('patient');
      const normalizedPatient = rawPatient
        ? rawPatient.startsWith('Patient/')
          ? rawPatient
          : `Patient/${rawPatient}`
        : null;
      const patient = me.roles.includes('patient')
        ? normalizedPatient && isOwnOrLinkedPatientRef(me, normalizedPatient)
          ? normalizedPatient
          : (me.fhirUser ?? registrations.get(me.sub))
        : rawPatient;
      const isDoctorOnly = me.roles.includes('doctor') && !me.roles.includes('nurse');
      const practitioner = isDoctorOnly && me.fhirUser ? me.fhirUser : qs.get('practitioner');
      const status = qs.get('status')?.split(',');
      const list = db.appointments
        .filter(
          (a) =>
            (!patient || a.participant?.some((p) => p.actor?.reference === patient)) &&
            (!practitioner || a.participant?.some((p) => p.actor?.reference === practitioner)) &&
            (!status || status.includes(a.status)) &&
            (qs.getAll('date').length === 0 || inRange(a.start, qs.getAll('date'))),
        )
        .sort((x, y) => dayjs(x.start).valueOf() - dayjs(y.start).valueOf());
      const rawCount = Number(qs.get('_count') ?? '100');
      const count = Number.isFinite(rawCount) && rawCount > 0 ? Math.min(Math.floor(rawCount), 100) : 100;
      const offset = Math.max(0, Number(qs.get('_page_token') ?? '0') || 0);
      const page = list.slice(offset, offset + count);
      const res = bundle(page);
      if (offset + count < list.length) {
        const nextQs = new URLSearchParams(qs);
        nextQs.set('_page_token', String(offset + count));
        res.link = [{ relation: 'next', url: `/fhir/Appointment?${nextQs}` }];
      }
      return HttpResponse.json(res);
    }),
  ),

  http.get(
    '/fhir/Appointment/:id',
    authed(({ request, params, me }) => {
      const appt = db.appointments.find((a) => a.id === params['id']);
      if (!appt) return outcome(request, 404, 'not-found');
      // Like the scheduling service, S12 answers 404 for another patient's appointment so its existence stays hidden.
      if (
        me.roles.includes('patient') &&
        !appt.participant?.some((p) => isOwnOrLinkedPatientRef(me, p.actor?.reference))
      ) {
        return outcome(request, 404, 'not-found');
      }
      return withEtag(appt);
    }),
  ),

  http.post(
    '/fhir/Appointment/:id/$cancel',
    authed(async ({ request, params, me }) => {
      if (!request.headers.get('Idempotency-Key')) return outcome(request, 428, 'idempotency-key-required');
      const appt = db.appointments.find((a) => a.id === params['id']);
      if (!appt) return outcome(request, 404, 'not-found');
      const ifMatch = request.headers.get('If-Match');
      if (!ifMatch) return outcome(request, 428, 'precondition-required');
      if (ifMatch !== `W/"${appt.meta?.versionId}"`) return outcome(request, 412, 'version-conflict');
      if (!me.roles.includes('patient') && !me.roles.includes('nurse')) return outcome(request, 403, 'forbidden');
      if (
        me.roles.includes('patient') &&
        !appt.participant?.some((p) => isOwnOrLinkedPatientRef(me, p.actor?.reference))
      ) {
        return outcome(request, 403, 'forbidden');
      }
      const body = (await request.json()) as Parameters;
      // S14: a nurse may also cancel an arrived appointment, with reason other only.
      const arrivedByNurse =
        me.roles.includes('nurse') && appt.status === 'arrived' && body.parameter?.[0]?.valueCode === 'other';
      if (appt.status !== 'booked' && !arrivedByNurse) return outcome(request, 409, 'invalid-state-transition');
      if (me.roles.includes('patient') && dayjs(appt.start).diff(dayjs(), 'minute') < 120) {
        return outcome(request, 422, 'cancellation-too-late');
      }
      appt.status = 'cancelled';
      appt.cancelationReason = { coding: [{ code: body.parameter?.[0]?.valueCode }] };
      appt.meta = { versionId: String(Number(appt.meta?.versionId ?? '1') + 1) };
      const slot = db.slots.find((s) => `Slot/${s.id}` === appt.slot?.[0]?.reference);
      if (slot && dayjs(slot.start).isAfter(dayjs())) slot.status = 'free';
      return withEtag(appt);
    }),
  ),

  http.post(
    '/fhir/Appointment/:id/$reschedule',
    authed(async ({ request, params, me }) => {
      const key = request.headers.get('Idempotency-Key');
      if (!key) return outcome(request, 428, 'idempotency-key-required');
      const raw = await request.text();
      const cacheKey = `reschedule:${params['id']}:${key}`;
      const seen = idempotency.get(cacheKey);
      if (seen) {
        if (seen.body !== raw) return outcome(request, 422, 'idempotency-key-reused');
        return withEtag(
          db.appointments.find((a) => a.id === seen.appointmentId)!,
          200,
        );
      }

      const appt = db.appointments.find((a) => a.id === params['id']);
      if (!appt) return outcome(request, 404, 'not-found');
      const ifMatch = request.headers.get('If-Match');
      if (!ifMatch) return outcome(request, 428, 'precondition-required');
      if (ifMatch !== `W/"${appt.meta?.versionId}"`) return outcome(request, 412, 'version-conflict');
      if (!me.roles.includes('patient') && !me.roles.includes('nurse')) return outcome(request, 403, 'forbidden');
      if (
        me.roles.includes('patient') &&
        !appt.participant?.some((p) => isOwnOrLinkedPatientRef(me, p.actor?.reference))
      ) {
        return outcome(request, 403, 'forbidden');
      }
      if (appt.status !== 'booked') return outcome(request, 409, 'invalid-state-transition');
      if (me.roles.includes('patient') && dayjs(appt.start).diff(dayjs(), 'minute') < 120) {
        return outcome(request, 422, 'cancellation-too-late');
      }

      const body = (raw ? JSON.parse(raw) : {}) as { slot?: { reference?: string }; comment?: string };
      const slotId = body.slot?.reference?.replace('Slot/', '');
      if (!slotId) return outcome(request, 400, 'validation-failed');
      const newSlot = db.slots.find((s) => s.id === slotId);
      if (!newSlot) return outcome(request, 404, 'not-found');

      if (newSlot.status !== 'free' || dayjs(newSlot.start).isBefore(dayjs())) {
        const slotSpecialty = newSlot.serviceType?.[0]?.coding?.[0]?.code;
        const byStart = (a: (typeof db.slots)[number], b: (typeof db.slots)[number]) => a.start.localeCompare(b.start);
        const sameDoctor = db.slots
          .filter(
            (s) =>
              s.id !== newSlot.id &&
              s.schedule.reference === newSlot.schedule.reference &&
              s.status === 'free' &&
              dayjs(s.start).isAfter(dayjs()),
          )
          .sort(byStart);
        const sameSpecialty = db.slots
          .filter(
            (s) =>
              s.id !== newSlot.id &&
              s.schedule.reference !== newSlot.schedule.reference &&
              s.serviceType?.[0]?.coding?.[0]?.code === slotSpecialty &&
              s.status === 'free' &&
              dayjs(s.start).isAfter(dayjs()),
          )
          .sort(byStart);
        const suggestions = [...sameDoctor, ...sameSpecialty].slice(0, 3);
        return outcome(
          request,
          409,
          'slot-unavailable',
          suggestions.length > 0
            ? {
                extension: [
                  {
                    url: 'https://shp.example.org/fhir/StructureDefinition/suggested-slots',
                    extension: suggestions.map((s) => ({
                      url: 'slot',
                      extension: [
                        { url: 'reference', valueReference: { reference: `Slot/${s.id}` } },
                        {
                          url: 'practitioner',
                          valueReference: {
                            reference: `Practitioner/${s.schedule.reference?.replace('Schedule/sch-', '') ?? ''}`,
                          },
                        },
                        { url: 'start', valueInstant: s.start },
                        { url: 'end', valueInstant: s.end },
                      ],
                    })),
                  },
                ],
              }
            : {},
        );
      }

      if (dayjs(newSlot.start).isAfter(dayjs().add(30, 'day'))) return outcome(request, 422, 'outside-booking-window');

      // Atomic swap: cancel old appointment, release old future slot, book new slot.
      appt.status = 'cancelled';
      appt.cancelationReason = { coding: [{ code: 'rescheduled' }] };
      appt.meta = { versionId: String(Number(appt.meta?.versionId ?? '1') + 1) };
      const oldSlot = db.slots.find((s) => `Slot/${s.id}` === appt.slot?.[0]?.reference);
      if (oldSlot && dayjs(oldSlot.start).isAfter(dayjs())) oldSlot.status = 'free';

      newSlot.status = 'busy';
      const pid = newSlot.schedule.reference?.replace('Schedule/sch-', '') ?? '';
      const patientParticipant = appt.participant?.find((p) => p.actor?.reference?.startsWith('Patient/'));
      const newAppt: Appointment = {
        resourceType: 'Appointment',
        id: `a-rs-${Date.now().toString(36)}-${db.appointments.length}`,
        meta: { versionId: '1' },
        status: 'booked',
        start: newSlot.start,
        end: newSlot.end,
        slot: [{ reference: `Slot/${newSlot.id}` }],
        serviceType: newSlot.serviceType ?? appt.serviceType,
        specialty: newSlot.serviceType ?? appt.specialty,
        // The server keeps the note in `comment` and does not copy it from the old appointment. `description` repeats it
        // like the appointments created by the mock $book.
        comment: body.comment?.trim() || undefined,
        description: body.comment?.trim() || undefined,
        extension: [
          {
            url: 'https://shp.example.org/fhir/StructureDefinition/rescheduled-from',
            valueReference: { reference: `Appointment/${appt.id}` },
          },
        ],
        participant: [
          ...(patientParticipant ? [patientParticipant] : []),
          { actor: { reference: `Practitioner/${pid}`, display: newSlot.schedule.display }, status: 'accepted' },
        ],
      };
      db.appointments.push(newAppt);
      idempotency.set(cacheKey, { body: raw, appointmentId: newAppt.id! });
      return withEtag(newAppt, 201);
    }),
  ),

  http.post(
    '/fhir/Appointment/:id/$check-in',
    authed(({ request, params, me }) => {
      if (!me.roles.includes('nurse')) return outcome(request, 403, 'forbidden');
      const appt = db.appointments.find((a) => a.id === params['id']);
      if (!appt) return outcome(request, 404, 'not-found');
      if (request.headers.get('If-Match') !== `W/"${appt.meta?.versionId}"`)
        return outcome(request, 412, 'version-conflict');
      if (appt.status !== 'booked') return outcome(request, 409, 'invalid-state-transition');
      const force = new URL(request.url).searchParams.get('force') === 'true';
      const sameDay = dayjs(appt.start).tz(VN_TIMEZONE).isSame(dayjs().tz(VN_TIMEZONE), 'day');
      const minutes = dayjs().diff(dayjs(appt.start), 'minute');
      if ((minutes < -60 || minutes > 30) && !(force && sameDay)) return outcome(request, 422, 'checkin-out-of-window');
      appt.status = 'arrived';
      appt.meta = { versionId: String(Number(appt.meta?.versionId ?? '1') + 1) };
      const patActor = appt.participant?.find((p) => p.actor?.reference?.startsWith('Patient/'))?.actor;
      const docActor = appt.participant?.find((p) => p.actor?.reference?.startsWith('Practitioner/'))?.actor;
      const alreadyLinked = db.encounters.some((e) =>
        e.appointment?.some((r) => r.reference === `Appointment/${appt.id}`),
      );
      if (!alreadyLinked && patActor?.reference) {
        const unlinkedSameDay = db.encounters.find(
          (e) =>
            !e.appointment?.length &&
            e.status === 'arrived' &&
            e.subject?.reference === patActor.reference &&
            (!docActor?.reference || e.participant?.some((p) => p.individual?.reference === docActor.reference)),
        );
        if (unlinkedSameDay) {
          unlinkedSameDay.appointment = [{ reference: `Appointment/${appt.id}` }];
        } else {
          db.encounters.push({
            resourceType: 'Encounter',
            id: `e-ci-${appt.id}`,
            meta: { versionId: '1' },
            status: 'arrived',
            class: { system: 'http://terminology.hl7.org/CodeSystem/v3-ActCode', code: 'AMB', display: 'Ngoại trú' },
            subject: { reference: patActor.reference, display: patActor.display },
            ...(docActor?.reference
              ? { participant: [{ individual: { reference: docActor.reference, display: docActor.display } }] }
              : {}),
            appointment: [{ reference: `Appointment/${appt.id}` }],
            serviceType: (appt.serviceType ?? appt.specialty)?.[0],
            period: { start: dayjs().format() },
            ...(appt.comment || appt.description
              ? { reasonCode: [{ text: appt.comment ?? appt.description ?? '' }] }
              : {}),
          });
        }
      }
      return withEtag(appt);
    }),
  ),

  http.post(
    '/fhir/Patient/_search',
    authed(async ({ request, me }) => {
      const form = new URLSearchParams(await request.text());
      const name = form.get('name');
      const phone = form.get('phone');
      const mrn = form.get('identifier')?.split('|')[1];
      // AC-SP.1: like the real API, every name needs at least 3 characters, also beside another parameter.
      if (form.getAll('name').some((n) => n.normalize('NFC').trim().length < 3))
        return outcome(request, 400, 'validation-failed');
      const list = db.patients.filter((p) => {
        if (name) return strip(`${p.name?.[0]?.family} ${p.name?.[0]?.given?.join(' ')}`).includes(strip(name));
        if (phone) return p.telecom?.some((t) => t.value === phone);
        if (mrn) return p.identifier?.some((i) => i.value === mrn);
        return false;
      });
      // C6 answers an abbreviated Patient; a doctor without Care for that patient gets only the birth year.
      const noCare = (id: string | undefined) => me.roles.includes('doctor') && NO_CARE_PATIENTS.includes(id ?? '');
      const abbreviated = list.map((p) => ({
        resourceType: 'Patient' as const,
        id: p.id,
        identifier: p.identifier?.filter((i) => i.system === 'urn:shp:mrn'),
        name: p.name,
        gender: p.gender,
        birthDate: noCare(p.id) ? p.birthDate?.slice(0, 4) : p.birthDate,
      }));
      return HttpResponse.json(bundle(abbreviated));
    }),
  ),

  http.get(
    '/fhir/Patient/:id',
    authed(({ request, params, me }) => {
      if (
        me.roles.includes('doctor') &&
        NO_CARE_PATIENTS.includes(params['id'] ?? '') &&
        !inBreakGlass(me, params['id'])
      ) {
        return outcome(request, 403, 'no-care-relationship');
      }
      const p = db.patients.find((x) => x.id === params['id']);
      if (!p) return outcome(request, 404, 'not-found');
      const reveal = new URL(request.url).searchParams.get('reveal');
      if (reveal !== null) {
        if (reveal !== 'national-id') return outcome(request, 400, 'validation-failed');
        if (!me.roles.includes('nurse')) return outcome(request, 403, 'forbidden');
        const clear = nationalIds.get(p.id!);
        const revealed: Patient = clear
          ? {
              ...p,
              identifier: [
                ...(p.identifier ?? []).filter((i) => i.system !== CCCD_SYSTEM),
                { system: CCCD_SYSTEM, value: clear },
              ],
            }
          : p;
        return withEtag(revealed);
      }
      return withEtag(p);
    }),
  ),

  // C20: a doctor without care opens a 60-minute read-only session; 409 when care exists or a session is still valid.
  http.post(
    '/api/v1/clinical/break-glass',
    authed(async ({ request, me }) => {
      if (!me.roles.includes('doctor')) return problemJson(request, 403, 'forbidden');
      const body = (await request.json()) as { patientId?: string; reason?: string };
      const reason = body.reason?.trim() ?? '';
      if (reason.length < 20 || reason.length > 500) return problemJson(request, 400, 'validation-failed');
      if (!db.patients.some((p) => p.id === body.patientId)) return problemJson(request, 404, 'not-found');
      if (!NO_CARE_PATIENTS.includes(body.patientId ?? '') || inBreakGlass(me, body.patientId)) {
        return problemJson(request, 409, 'invalid-state-transition');
      }
      const until = Date.now() + BREAK_GLASS_MINUTES * 60_000;
      breakGlass.set(`${me.sub}|${body.patientId}`, until);
      return HttpResponse.json({ expiresAt: new Date(until).toISOString() }, { status: 201 });
    }),
  ),

  // C19: the merged timeline, newest first, with types, from/to, limit and cursor; `partial` without documents.
  http.get(
    '/api/v1/clinical/patients/:id/timeline',
    authed(({ request, params, me }) => {
      const id = params['id'] ?? '';
      if (!me.roles.includes('doctor') && !me.roles.includes('nurse')) return problemJson(request, 403, 'forbidden');
      if (me.roles.includes('doctor') && NO_CARE_PATIENTS.includes(id) && !inBreakGlass(me, id)) {
        return problemJson(request, 403, 'no-care-relationship');
      }
      if (!db.patients.some((p) => p.id === id)) return problemJson(request, 404, 'not-found');
      const qs = new URL(request.url).searchParams;
      const types = qs.get('types')?.split(',') ?? [...TIMELINE_TYPES];
      const limit = Number(qs.get('limit') ?? '20');
      const [from, to] = [qs.get('from'), qs.get('to')];
      if (types.some((x) => !TIMELINE_TYPES.includes(x as TimelineType)) || !(limit >= 1 && limit <= 50)) {
        return problemJson(request, 400, 'validation-failed');
      }
      const all = timelineItems(id).filter(
        (i) =>
          types.includes(i.type) && (!from || !dayjs(i.time).isBefore(from)) && (!to || !dayjs(i.time).isAfter(to)),
      );
      // opaque like the server's: the ref of the last item of the page before
      const cursor = qs.get('cursor');
      const start = cursor ? all.findIndex((i) => i.ref === atob(cursor)) + 1 : 0;
      const items = all.slice(start, start + limit);
      const more = start + limit < all.length;
      const partial = types.includes('document') && DOCUMENTS_DOWN_PATIENTS.includes(id) ? ['document'] : undefined;
      return HttpResponse.json({ items, nextCursor: more ? btoa(items.at(-1)!.ref) : undefined, partial });
    }),
  ),

  // D1: start an upload; the same key and body return the same document with a new link.
  http.post(
    '/api/v1/documents/uploads',
    authed(async ({ request, me }) => {
      if (!me.roles.includes('doctor') && !me.roles.includes('nurse')) return problemJson(request, 403, 'forbidden');
      const key = request.headers.get('Idempotency-Key');
      if (!key) return problemJson(request, 428, 'idempotency-key-required');
      const raw = await request.text();
      const body = JSON.parse(raw) as {
        patientId?: string;
        type?: string;
        title?: string;
        fileName?: string;
        contentType?: string;
        size?: number;
        sha256?: string;
      };
      if (!db.patients.some((p) => p.id === body.patientId) || !DOCUMENT_TYPES.includes(body.type ?? '')) {
        return problemJson(request, 400, 'validation-failed');
      }
      if (me.roles.includes('doctor') && noCare(me, body.patientId!)) {
        return problemJson(request, 403, 'no-care-relationship');
      }
      if (!['application/pdf', 'image/jpeg', 'image/png'].includes(body.contentType ?? '')) {
        return problemJson(request, 415, 'invalid-file-type');
      }
      if (!body.size || body.size > 20_971_520) return problemJson(request, 413, 'file-too-large');
      if (!/^[0-9a-f]{64}$/.test(body.sha256 ?? '')) return problemJson(request, 400, 'validation-failed');
      let upload = uploads.get(`${me.sub}|${key}`);
      const replayed = !!upload;
      if (upload && upload.body !== raw) return problemJson(request, 422, 'idempotency-key-reused');
      if (!upload) {
        const documentId = crypto.randomUUID();
        upload = {
          uploadId: crypto.randomUUID(),
          documentId,
          key,
          body: raw,
          stored: false,
          completed: false,
        };
        uploads.set(`${me.sub}|${key}`, upload);
        documents.push({
          id: documentId,
          patientId: body.patientId!,
          type: body.type!,
          title: body.title ?? '',
          date: new Date().toISOString(),
          contentType: body.contentType!,
          size: body.size,
          createdBy: me.sub,
          state: 'pending-upload',
          scanReads: 0,
        });
      }
      return HttpResponse.json(
        {
          uploadId: upload.uploadId,
          documentId: upload.documentId,
          upload: {
            method: 'PUT',
            url: new URL(`${STORAGE}/${upload.uploadId}`, request.url).href,
            headers: { 'Content-Type': body.contentType },
            expiresAt: new Date(Date.now() + 10 * 60_000).toISOString(),
          },
        },
        { status: replayed ? 200 : 201 },
      );
    }),
  ),

  // The storage itself: no token, only the signed link.
  http.put(`${STORAGE}/:id`, async ({ request, params }) => {
    const upload = [...uploads.values()].find((u) => u.uploadId === params['id']);
    if (!upload || request.headers.has('Authorization')) return new HttpResponse(null, { status: 403 });
    await request.arrayBuffer();
    upload.stored = true;
    return new HttpResponse(null, { status: 200 });
  }),

  // D2: only once, and only when the file is in the storage.
  http.post(
    '/api/v1/documents/uploads/:id/complete',
    authed(({ request, params }) => {
      const upload = [...uploads.values()].find((u) => u.uploadId === params['id']);
      if (!upload) return problemJson(request, 404, 'not-found');
      if (upload.completed) return problemJson(request, 409, 'invalid-state-transition');
      if (!upload.stored) return problemJson(request, 422, 'upload-incomplete');
      upload.completed = true;
      documents.find((d) => d.id === upload.documentId)!.state = 'scanning';
      return HttpResponse.json({ documentId: upload.documentId, state: 'scanning' }, { status: 202 });
    }),
  ),

  // D4: by id like the server (oldest first); a patient only gets their own released documents.
  http.get(
    '/fhir/DocumentReference',
    authed(({ request, me }) => {
      const qs = new URL(request.url).searchParams;
      const patientRole = me.roles.includes('patient');
      const own = (me.fhirUser ?? registrations.get(me.sub))?.split('/')[1];
      const requestedPid = qs.get('patient')?.replace('Patient/', '');
      const allowedLinkedPid =
        patientRole &&
        requestedPid &&
        activeLinksFor(me.sub).some(
          (l) => l.patientId === requestedPid && (l.scope === 'full' || l.scope === 'records'),
        )
          ? requestedPid
          : undefined;
      if (patientRole && requestedPid && requestedPid !== own && !allowedLinkedPid) {
        return outcome(request, 403, 'forbidden');
      }
      const patientId = patientRole ? (allowedLinkedPid ?? own) : requestedPid;
      if (!patientId) return outcome(request, 400, 'validation-failed');
      if (!patientRole && !me.roles.includes('doctor') && !me.roles.includes('nurse')) {
        return outcome(request, 403, 'forbidden');
      }
      if (me.roles.includes('doctor') && noCare(me, patientId)) return outcome(request, 403, 'break-glass-required');
      const all = documents.filter(
        (d) =>
          d.patientId === patientId &&
          (!patientRole || d.released) &&
          (d.state !== 'pending-upload' || d.createdBy === me.sub),
      );
      const count = Number(qs.get('_count') ?? '20');
      const start = Number(qs.get('_page_token') ?? '0');
      const page = all.slice(start, start + count);
      for (const d of page) {
        if (d.state === 'scanning' && ++d.scanReads > 1) d.state = 'available';
      }
      const next = new URL(request.url);
      next.searchParams.set('_page_token', String(start + count));
      return HttpResponse.json({
        resourceType: 'Bundle',
        type: 'searchset',
        link: start + count < all.length ? [{ relation: 'next', url: next.href }] : [],
        entry: page.map((d) => ({ resource: toDocumentReference(d) })),
      } satisfies Bundle);
    }),
  ),

  // D5: a five-minute link to a generated fake file.
  http.post(
    '/api/v1/documents/:id/download-url',
    authed(({ request, params, me }) => {
      const d = documents.find((x) => x.id === params['id']);
      const own = (me.fhirUser ?? registrations.get(me.sub))?.split('/')[1];
      if (!d || (me.roles.includes('patient') && (d.patientId !== own || !d.released))) {
        return problemJson(request, 404, 'not-found');
      }
      if (me.roles.includes('doctor') && noCare(me, d.patientId)) {
        return problemJson(request, 403, 'break-glass-required');
      }
      if (d.state !== 'available') return problemJson(request, 409, 'invalid-state-transition');
      const mockScanSvg = `<svg xmlns="http://www.w3.org/2000/svg" width="750" height="1000" viewBox="0 0 750 1000">
        <rect width="750" height="1000" fill="#fbfaf6"/>
        <rect x="30" y="30" width="690" height="940" fill="#ffffff" stroke="#d0d7de" stroke-width="2"/>
        <text x="55" y="78" font-family="sans-serif" font-size="16" font-weight="bold" fill="#0f6d62">BỆNH VIỆN ĐA KHOA THÔNG MINH TP.HCM</text>
        <text x="55" y="102" font-family="sans-serif" font-size="13" fill="#4f6672">KHOA XÉT NGHIỆM SINH HÓA - HUYẾT HỌC</text>
        <text x="520" y="78" font-family="monospace" font-size="13" fill="#263238">Mã phiếu: XN-2026-0842</text>
        <line x1="55" y1="120" x2="695" y2="120" stroke="#0f6d62" stroke-width="2"/>
        <text x="375" y="162" text-anchor="middle" font-family="sans-serif" font-size="21" font-weight="bold" fill="#263238">PHIẾU KẾT QUẢ XÉT NGHIỆM SINH HÓA MÁU</text>
        <rect x="55" y="190" width="640" height="115" rx="6" fill="#f5f7f8" stroke="#e3e8ec"/>
        <text x="75" y="220" font-family="sans-serif" font-size="14" fill="#263238">Họ và tên BN: <tspan font-weight="bold">NGUYỄN THỊ LAN</tspan></text>
        <text x="430" y="220" font-family="sans-serif" font-size="14" fill="#263238">Năm sinh: 1988 (Nữ)</text>
        <text x="75" y="252" font-family="sans-serif" font-size="14" fill="#263238">Mã bệnh nhân: BN-2026-0001</text>
        <text x="430" y="252" font-family="sans-serif" font-size="14" fill="#263238">Khoa chỉ định: Tim mạch</text>
        <text x="75" y="284" font-family="sans-serif" font-size="14" fill="#263238">Chẩn đoán: Tăng huyết áp / Theo dõi Đái tháo đường típ 2</text>
        <rect x="55" y="335" width="640" height="38" fill="#0f6d62"/>
        <text x="75" y="359" font-family="sans-serif" font-size="13" font-weight="bold" fill="#ffffff">CHỈ SỐ XÉT NGHIỆM</text>
        <text x="330" y="359" font-family="sans-serif" font-size="13" font-weight="bold" fill="#ffffff">KẾT QUẢ</text>
        <text x="450" y="359" font-family="sans-serif" font-size="13" font-weight="bold" fill="#ffffff">ĐƠN VỊ</text>
        <text x="555" y="359" font-family="sans-serif" font-size="13" font-weight="bold" fill="#ffffff">TRỊ SỐ THAM CHIẾU</text>
        <text x="75" y="422" font-family="sans-serif" font-size="14" fill="#263238">Đường huyết lúc đói (Glucose)</text>
        <text x="335" y="422" font-family="monospace" font-size="15" font-weight="bold" fill="#c62828">7.8 (Cao)</text>
        <text x="450" y="422" font-family="sans-serif" font-size="14" fill="#263238">mmol/L</text>
        <text x="555" y="422" font-family="sans-serif" font-size="13" fill="#4f6672">3.9 - 5.6</text>
        <line x1="55" y1="442" x2="695" y2="442" stroke="#e3e8ec"/>
        <text x="75" y="492" font-family="sans-serif" font-size="14" fill="#263238">HbA1c (Định lượng)</text>
        <text x="335" y="492" font-family="monospace" font-size="15" font-weight="bold" fill="#c62828">7.4 (Cao)</text>
        <text x="450" y="492" font-family="sans-serif" font-size="14" fill="#263238">%</text>
        <text x="555" y="492" font-family="sans-serif" font-size="13" fill="#4f6672">4.0 - 6.0</text>
        <line x1="55" y1="512" x2="695" y2="512" stroke="#e3e8ec"/>
        <text x="75" y="562" font-family="sans-serif" font-size="14" fill="#263238">Cholesterol toàn phần</text>
        <text x="335" y="562" font-family="monospace" font-size="15" font-weight="bold" fill="#b26a00">6.1 (Tăng)</text>
        <text x="450" y="562" font-family="sans-serif" font-size="14" fill="#263238">mmol/L</text>
        <text x="555" y="562" font-family="sans-serif" font-size="13" fill="#4f6672">&lt; 5.2</text>
        <line x1="55" y1="582" x2="695" y2="582" stroke="#e3e8ec"/>
        <text x="75" y="632" font-family="sans-serif" font-size="14" fill="#263238">Creatinine huyết thanh</text>
        <text x="335" y="632" font-family="monospace" font-size="15" font-weight="bold" fill="#263238">98</text>
        <text x="450" y="632" font-family="sans-serif" font-size="14" fill="#263238">µmol/L</text>
        <text x="555" y="632" font-family="sans-serif" font-size="13" fill="#4f6672">53 - 106</text>
        <line x1="55" y1="655" x2="695" y2="655" stroke="#e3e8ec"/>
        <circle cx="545" cy="815" r="56" fill="none" stroke="#c62828" stroke-width="2.5" opacity="0.65"/>
        <text x="545" y="812" text-anchor="middle" font-family="sans-serif" font-size="11" font-weight="bold" fill="#c62828" opacity="0.7">KHOA XÉT NGHIỆM</text>
        <text x="545" y="828" text-anchor="middle" font-family="sans-serif" font-size="10" fill="#c62828" opacity="0.7">ĐÃ KIỂM TRA</text>
        <text x="545" y="730" text-anchor="middle" font-family="sans-serif" font-size="13" font-weight="bold" fill="#263238">TRƯỞNG KHOA XÉT NGHIỆM</text>
        <text x="545" y="895" text-anchor="middle" font-family="sans-serif" font-size="13" font-weight="bold" fill="#263238">TS.BS. Trần Quốc Bảo</text>
      </svg>`;
      // the service worker does not answer a page load, so the browser gets an object URL; jsdom has none
      const url =
        typeof URL.createObjectURL === 'function'
          ? URL.createObjectURL(new Blob([mockScanSvg], { type: 'image/svg+xml' }))
          : new URL(`${STORAGE}/${d.id}`, request.url).href;
      return HttpResponse.json({
        url,
        expiresAt: new Date(Date.now() + 5 * 60_000).toISOString(),
        fileName: `${d.id}-phieu-xet-nghiem.svg`,
        contentType: typeof URL.createObjectURL === 'function' ? 'image/svg+xml' : d.contentType,
      });
    }),
  ),

  // D6: doctors with care, once.
  http.post(
    '/api/v1/documents/:id/release',
    authed(({ request, params, me }) => {
      const d = documents.find((x) => x.id === params['id']);
      if (!d) return problemJson(request, 404, 'not-found');
      if (!me.roles.includes('doctor')) return problemJson(request, 403, 'forbidden');
      if (noCare(me, d.patientId)) return problemJson(request, 403, 'no-care-relationship');
      if (d.state !== 'available' || d.released) return problemJson(request, 409, 'invalid-state-transition');
      d.released = new Date().toISOString();
      return HttpResponse.json({ documentId: d.id, releasedToPatient: true, releasedAt: d.released });
    }),
  ),

  // C31: the doctor's own live sessions, soonest expiry first.
  http.get(
    '/api/v1/clinical/break-glass',
    authed(({ request, me }) => {
      if (!me.roles.includes('doctor')) return problemJson(request, 403, 'forbidden');
      const items = [...breakGlass]
        .filter(([key, until]) => key.startsWith(`${me.sub}|`) && until > Date.now())
        .sort(([, a], [, b]) => a - b)
        .map(([key, until]) => ({ patientId: key.slice(me.sub.length + 1), expiresAt: new Date(until).toISOString() }));
      return HttpResponse.json({ items });
    }),
  ),

  // C12 read, C11 $start, C13 PUT (09 §3): the visit as the encounter screen uses it.
  http.get(
    '/fhir/Encounter/:id',
    authed(({ request, params }) => {
      const e = db.encounters.find((x) => x.id === params['id']);
      return e ? withEtag(e) : outcome(request, 404, 'not-found');
    }),
  ),

  http.post(
    '/fhir/Encounter/:id/$start',
    authed(({ request, params, me }) => {
      const e = db.encounters.find((x) => x.id === params['id']);
      if (!e) return outcome(request, 404, 'not-found');
      if (!me.roles.includes('doctor') || e.participant?.[0]?.individual?.reference !== me.fhirUser) {
        return outcome(request, 403, 'forbidden');
      }
      if (e.status !== 'arrived') return outcome(request, 409, 'invalid-state-transition');
      e.status = 'in-progress';
      e.meta = { versionId: String(Number(e.meta?.versionId ?? '1') + 1) };
      return withEtag(e);
    }),
  ),

  http.put(
    '/fhir/Encounter/:id',
    authed(async ({ request, params, me }) => {
      const e = db.encounters.find((x) => x.id === params['id']);
      if (!e) return outcome(request, 404, 'not-found');
      if (!me.roles.includes('doctor')) return outcome(request, 403, 'forbidden');
      const ifMatch = request.headers.get('If-Match');
      if (!ifMatch) return outcome(request, 428, 'precondition-required');
      if (ifMatch !== `W/"${e.meta?.versionId ?? '1'}"`) return outcome(request, 412, 'version-conflict');
      if (e.status === 'finished') return outcome(request, 409, 'invalid-state-transition');
      const body = (await request.json()) as Encounter;
      // only the reason, the clinical note and the diagnoses are taken (C13)
      e.reasonCode = body.reasonCode;
      e.diagnosis = body.diagnosis;
      e.extension = [
        ...(e.extension ?? []).filter((x) => !x.url.endsWith('/clinical-note')),
        ...(body.extension ?? []).filter((x) => x.url.endsWith('/clinical-note')),
      ];
      e.meta = { versionId: String(Number(e.meta?.versionId ?? '1') + 1) };
      return withEtag(e);
    }),
  ),

  // C14 $finish, C15 $addendum, C17 Condition, C18 AllergyIntolerance (09 §3).
  http.post(
    '/fhir/Encounter/:id/$finish',
    authed(({ request, params, me }) => {
      const e = db.encounters.find((x) => x.id === params['id']);
      if (!e) return outcome(request, 404, 'not-found');
      if (!me.roles.includes('doctor')) return outcome(request, 403, 'forbidden');
      if (e.status === 'finished') return outcome(request, 409, 'invalid-state-transition');
      const diagnosed = db.conditions.some(
        (c) =>
          c.encounter?.reference === `Encounter/${e.id}` &&
          c.category?.[0]?.coding?.[0]?.code === 'encounter-diagnosis' &&
          c.verificationStatus?.coding?.[0]?.code !== 'entered-in-error',
      );
      if (!diagnosed) return outcome(request, 422, 'diagnosis-required');
      e.status = 'finished';
      e.period = { ...e.period, end: new Date().toISOString() };
      e.meta = { versionId: String(Number(e.meta?.versionId ?? '1') + 1) };
      return withEtag(e);
    }),
  ),

  http.post(
    '/fhir/Encounter/:id/$addendum',
    authed(async ({ request, params, me }) => {
      const e = db.encounters.find((x) => x.id === params['id']);
      if (!e) return outcome(request, 404, 'not-found');
      if (!me.roles.includes('doctor')) return outcome(request, 403, 'forbidden');
      const ifMatch = request.headers.get('If-Match');
      if (!ifMatch) return outcome(request, 428, 'precondition-required');
      if (ifMatch !== `W/"${e.meta?.versionId ?? '1'}"`) return outcome(request, 412, 'version-conflict');
      if (e.status !== 'finished') return outcome(request, 409, 'invalid-state-transition');
      const { text } = (await request.json()) as { text?: string };
      if (!text || text.length > 4000) return outcome(request, 400, 'validation-failed');
      e.extension = [
        ...(e.extension ?? []),
        {
          url: 'https://shp.example.org/fhir/StructureDefinition/addendum',
          extension: [
            { url: 'author', valueReference: { reference: me.fhirUser } },
            { url: 'recordedAt', valueDateTime: new Date().toISOString() },
            { url: 'text', valueMarkdown: text },
          ],
        },
      ];
      e.meta = { versionId: String(Number(e.meta?.versionId ?? '1') + 1) };
      return withEtag(e);
    }),
  ),

  http.post(
    '/fhir/Condition',
    authed(async ({ request, me }) => {
      if (!me.roles.includes('doctor')) return outcome(request, 403, 'forbidden');
      const c = (await request.json()) as Condition;
      if (!c.code?.coding?.[0]?.code || !c.subject?.reference) return outcome(request, 400, 'validation-failed');
      const created: Condition = {
        ...c,
        id: `c-new-${db.conditions.length + 1}`,
        meta: { versionId: '1' },
        recorder: me.fhirUser ? { reference: me.fhirUser } : undefined,
        recordedDate: new Date().toISOString(),
      };
      db.conditions.push(created);
      return HttpResponse.json(created, { status: 201 });
    }),
  ),

  http.put(
    '/fhir/Condition/:id',
    authed(async ({ request, params, me }) => {
      const c = db.conditions.find((x) => x.id === params['id']);
      if (!c) return outcome(request, 404, 'not-found');
      if (!me.roles.includes('doctor')) return outcome(request, 403, 'forbidden');
      const ifMatch = request.headers.get('If-Match');
      if (!ifMatch) return outcome(request, 428, 'precondition-required');
      if (ifMatch !== `W/"${c.meta?.versionId ?? '1'}"`) return outcome(request, 412, 'version-conflict');
      const body = (await request.json()) as Condition;
      c.verificationStatus = body.verificationStatus;
      c.clinicalStatus = body.clinicalStatus;
      c.meta = { versionId: String(Number(c.meta?.versionId ?? '1') + 1) };
      return withEtag(c);
    }),
  ),

  http.post(
    '/fhir/AllergyIntolerance',
    authed(async ({ request, me }) => {
      if (!me.roles.includes('doctor') && !me.roles.includes('nurse')) return outcome(request, 403, 'forbidden');
      const a = (await request.json()) as AllergyIntolerance;
      if (!a.code?.text || !a.patient?.reference) return outcome(request, 400, 'validation-failed');
      const created: AllergyIntolerance = {
        ...a,
        id: `al-new-${db.allergies.length + 1}`,
        meta: { versionId: '1' },
        recorder: me.fhirUser ? { reference: me.fhirUser } : undefined,
        recordedDate: new Date().toISOString(),
      };
      db.allergies.push(created);
      return HttpResponse.json(created, { status: 201 });
    }),
  ),

  // C16 create: one vital sign of an unfinished visit; outside the plausible range -> 422 value-out-of-range.
  http.post(
    '/fhir/Observation',
    authed(async ({ request, me }) => {
      if (!me.roles.includes('doctor') && !me.roles.includes('nurse')) return outcome(request, 403, 'forbidden');
      const o = (await request.json()) as Observation;
      const encounter = db.encounters.find((x) => `Encounter/${x.id}` === o.encounter?.reference);
      if (!encounter) return outcome(request, 400, 'validation-failed');
      if (encounter.status === 'finished') return outcome(request, 409, 'invalid-state-transition');
      const values = o.component?.length
        ? o.component.map((c) => [c.code?.coding?.[0]?.code, c.valueQuantity?.value] as const)
        : [[o.code?.coding?.[0]?.code, o.valueQuantity?.value] as const];
      for (const [code, value] of values) {
        const range = PLAUSIBLE[code ?? ''];
        if (!range || value === undefined) return outcome(request, 400, 'validation-failed');
        if (value < range[0] || value > range[1]) return outcome(request, 422, 'value-out-of-range');
      }
      const created: Observation = {
        ...o,
        id: `o-new-${db.observations.length + 1}`,
        meta: { versionId: '1' },
        performer: me.fhirUser ? [{ reference: me.fhirUser }] : undefined,
      };
      db.observations.push(created);
      return HttpResponse.json(created, { status: 201 });
    }),
  ),

  http.get(
    '/fhir/Encounter',
    authed(({ request }) => {
      const qs = new URL(request.url).searchParams;
      const patient = qs.get('patient');
      const status = qs.get('status');
      const list = db.encounters
        .filter((e) => (!patient || e.subject?.reference === patient) && (!status || e.status === status))
        .sort((x, y) => dayjs(y.period?.start).valueOf() - dayjs(x.period?.start).valueOf());
      return HttpResponse.json(bundle(list));
    }),
  ),

  http.get(
    '/fhir/Condition',
    authed(({ request }) => {
      const patient = new URL(request.url).searchParams.get('patient');
      return HttpResponse.json(bundle(db.conditions.filter((c) => c.subject?.reference === patient)));
    }),
  ),

  http.get(
    '/fhir/Condition/:id',
    authed(({ request, params }) => {
      const found = db.conditions.find((c) => c.id === params['id']);
      return found ? HttpResponse.json(found) : outcome(request, 404, 'not-found');
    }),
  ),

  http.get(
    '/fhir/Observation/:id',
    authed(({ request, params }) => {
      const found = db.observations.find((o) => o.id === params['id']);
      return found ? HttpResponse.json(found) : outcome(request, 404, 'not-found');
    }),
  ),

  http.get(
    '/fhir/AllergyIntolerance',
    authed(({ request }) => {
      const patient = new URL(request.url).searchParams.get('patient');
      return HttpResponse.json(bundle(db.allergies.filter((a) => a.patient?.reference === patient)));
    }),
  ),

  http.get(
    '/fhir/Observation',
    authed(({ request }) => {
      const patient = new URL(request.url).searchParams.get('patient');
      return HttpResponse.json(bundle(db.observations.filter((o) => o.subject?.reference === patient)));
    }),
  ),
];
