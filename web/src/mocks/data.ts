import type {
  AllergyIntolerance,
  Appointment,
  Condition,
  Encounter,
  Observation,
  Patient,
  Practitioner,
  PractitionerRole,
  Schedule,
  Slot,
} from '@medplum/fhirtypes';
import dayjs, { type Dayjs } from 'dayjs';
import type { LeaveRequest, ScheduleTemplate } from '@/api/scheduling';
import { SPECIALTIES, systemUrl } from '@/api/terminology';

/**
 * FAKE data for mock mode and tests, per docs/00-synthetic-data.md:
 * made-up Vietnamese names, phone numbers in the reserved 09000xxxxx range, MR numbers prefixed BN-2026, not real people.
 * Recreated on every createDb() call relative to the current date, so schedules always sit around "today".
 */
export type MockScheduleTemplate = ScheduleTemplate;

export interface MockDb {
  practitioners: Practitioner[];
  roles: PractitionerRole[];
  schedules: Schedule[];
  templates: Record<string, MockScheduleTemplate[]>;
  patients: Patient[];
  slots: Slot[];
  appointments: Appointment[];
  encounters: Encounter[];
  conditions: Condition[];
  allergies: AllergyIntolerance[];
  observations: Observation[];
  leaveRequests: LeaveRequest[];
}

const DOCTORS: [string, string, string, string][] = [
  // id, family name, given name, specialty
  ['pr-001', 'Lê', 'Minh Quân', 'cardiology'],
  ['pr-002', 'Phạm', 'Thu Trang', 'cardiology'],
  ['pr-003', 'Đỗ', 'Văn Hải', 'internal-medicine'],
  ['pr-004', 'Bùi', 'Ngọc Anh', 'internal-medicine'],
  ['pr-005', 'Hoàng', 'Gia Bảo', 'pediatrics'],
  ['pr-006', 'Vũ', 'Thanh Hương', 'obstetrics-gynecology'],
  ['pr-007', 'Đặng', 'Quốc Việt', 'dermatology'],
  ['pr-008', 'Ngô', 'Mai Phương', 'ent'],
  ['pr-009', 'Trịnh', 'Đức Long', 'ophthalmology'],
  ['pr-010', 'Lý', 'Hoài Nam', 'orthopedics'],
  ['pr-011', 'Phan', 'Bích Ngọc', 'neurology'],
  ['pr-012', 'Tạ', 'Công Minh', 'gastroenterology'],
];

const PATIENTS: [string, string, string, 'male' | 'female', string][] = [
  // id, family name, middle name + given name, sex, date of birth
  ['p-001', 'Nguyễn', 'Thị Lan', 'female', '1988-04-12'],
  ['p-002', 'Trần', 'Văn Bình', 'male', '1956-09-03'],
  ['p-003', 'Lê', 'Hoàng Yến', 'female', '2015-01-27'],
  ['p-004', 'Phạm', 'Quang Dũng', 'male', '1972-11-30'],
  ['p-005', 'Hoàng', 'Thị Mai', 'female', '1994-06-18'],
  ['p-006', 'Vũ', 'Minh Khang', 'male', '2001-02-08'],
  ['p-007', 'Đặng', 'Thu Thảo', 'female', '1979-12-21'],
  ['p-008', 'Bùi', 'Anh Tuấn', 'male', '1965-03-14'],
];

const SLOT_TIMES = [
  '08:00',
  '08:30',
  '09:00',
  '09:30',
  '10:00',
  '10:30',
  '11:00',
  '13:30',
  '14:00',
  '14:30',
  '15:00',
  '15:30',
  '16:00',
];

function at(day: Dayjs, hhmm: string): Dayjs {
  const [h, m] = hhmm.split(':').map(Number);
  return day
    .hour(h ?? 0)
    .minute(m ?? 0)
    .second(0)
    .millisecond(0);
}

/** Stable pseudo-random number from a string (so data is identical across runs). */
function hash(s: string): number {
  let h = 2166136261;
  for (const c of s) h = Math.imul(h ^ c.charCodeAt(0), 16777619);
  return Math.abs(h);
}

export function patientRef(id: string): { reference: string; display: string } {
  const p = PATIENTS.find((x) => x[0] === id);
  return { reference: `Patient/${id}`, display: p ? `${p[1]} ${p[2]}` : id };
}

export function practitionerRef(id: string): { reference: string; display: string } {
  const d = DOCTORS.find((x) => x[0] === id);
  return { reference: `Practitioner/${id}`, display: d ? `BS. ${d[1]} ${d[2]}` : id };
}

export function createDb(now: Dayjs = dayjs()): MockDb {
  const specialtySystem = systemUrl('specialty');
  const practitioners: Practitioner[] = DOCTORS.map(([id, family, given]) => ({
    resourceType: 'Practitioner',
    id,
    active: true,
    name: [{ family, given: [given], prefix: ['BS.'] }],
  }));
  const roles: PractitionerRole[] = DOCTORS.map(([id, , , specialty]) => ({
    resourceType: 'PractitionerRole',
    id: `role-${id}`,
    active: true,
    practitioner: { reference: `Practitioner/${id}` },
    specialty: [
      {
        coding: [
          {
            system: specialtySystem,
            code: specialty,
            display: SPECIALTIES.find((s) => s.code === specialty)?.display,
          },
        ],
      },
    ],
  }));

  // Seed active schedules for pr-001..pr-011; leave pr-012 (gastroenterology) without a schedule for create-schedule demos/tests.
  const todayDate = now.startOf('day');
  const todayIso = todayDate.format('YYYY-MM-DD');
  const horizonStart = todayDate.toISOString();
  const horizonEnd = todayDate.add(30, 'day').hour(23).minute(59).second(59).toISOString();
  const schedules: Schedule[] = DOCTORS.slice(0, 11).map(([pid, , , specialty], i) => ({
    resourceType: 'Schedule',
    id: `sch-${pid}`,
    meta: { versionId: '1', lastUpdated: horizonStart },
    active: true,
    actor: [practitionerRef(pid)],
    specialty: [
      {
        coding: [
          {
            system: specialtySystem,
            code: specialty,
            display: SPECIALTIES.find((s) => s.code === specialty)?.display,
          },
        ],
      },
    ],
    planningHorizon: { start: horizonStart, end: horizonEnd },
    comment: `Phòng khám ${201 + i}`,
  }));

  const templates: Record<string, MockScheduleTemplate[]> = {};
  for (const sch of schedules) {
    const id = sch.id!;
    templates[id] = [1, 3, 5].flatMap((weekday) => [
      {
        id: `tpl-${id}-${weekday}-am`,
        weekday,
        startTime: '08:00',
        endTime: '11:30',
        slotMinutes: 15,
        validFrom: todayIso,
        validTo: null,
      },
      {
        id: `tpl-${id}-${weekday}-pm`,
        weekday,
        startTime: '13:30',
        endTime: '16:30',
        slotMinutes: 15,
        validFrom: todayIso,
        validTo: null,
      },
    ]);
  }

  const patients: Patient[] = PATIENTS.map(([id, family, given, gender, birthDate], i) => ({
    resourceType: 'Patient',
    id,
    active: true,
    meta: { versionId: '1' },
    identifier: [{ system: 'urn:shp:mrn', value: `BN-2026-${String(i + 1).padStart(6, '0')}` }],
    name: [{ family, given: [given] }],
    gender,
    birthDate,
    telecom: [
      { system: 'phone', value: `09000${String(10001 + i * 37).padStart(5, '0')}` },
      { system: 'email', value: `${id}@synthetic.example.test` },
    ],
  }));

  // Slots: from this Monday to 21 days later, workdays (Mon–Fri), 13 slots per doctor per day.
  const slots: Slot[] = [];
  const monday = now.startOf('day').subtract((now.day() + 6) % 7, 'day');
  for (let d = 0; d < 28; d++) {
    const day = monday.add(d, 'day');
    if (day.day() === 0 || day.day() === 6) continue;
    for (const [pid, , , specialty] of DOCTORS) {
      for (const t of SLOT_TIMES) {
        const start = at(day, t);
        const id = `s-${pid}-${start.format('YYYYMMDDHHmm')}`;
        const r = hash(id) % 10;
        slots.push({
          resourceType: 'Slot',
          id,
          schedule: { reference: `Schedule/sch-${pid}`, display: practitionerRef(pid).display },
          serviceType: [{ coding: [{ system: specialtySystem, code: specialty }] }],
          status: r === 0 ? 'busy-unavailable' : r <= 2 ? 'busy' : 'free',
          start: start.format(),
          end: start.add(30, 'minute').format(),
          meta: { versionId: '1' },
        });
      }
    }
  }

  const slotOf = (pid: string, start: Dayjs) => slots.find((s) => s.id === `s-${pid}-${start.format('YYYYMMDDHHmm')}`);
  const appointments: Appointment[] = [];
  function addAppt(
    id: string,
    patientId: string,
    pid: string,
    start: Dayjs,
    status: Appointment['status'],
    reason?: string,
  ) {
    const slot = slotOf(pid, start);
    if (slot) slot.status = 'busy';
    appointments.push({
      resourceType: 'Appointment',
      id,
      meta: { versionId: '1' },
      status,
      start: start.format(),
      end: start.add(30, 'minute').format(),
      slot: slot ? [{ reference: `Slot/${slot.id}` }] : undefined,
      serviceType: [{ coding: [{ system: specialtySystem, code: DOCTORS.find((d) => d[0] === pid)?.[3] }] }],
      description: reason,
      participant: [
        { actor: patientRef(patientId), status: 'accepted' },
        { actor: practitionerRef(pid), status: 'accepted' },
      ],
    });
  }

  // The nearest workday from today (on weekends, step back to Friday so the queue has data).
  let workday = now.startOf('day');
  while (workday.day() === 0 || workday.day() === 6) workday = workday.subtract(1, 'day');
  const nextWorkday = (n: number) => {
    let d = now.startOf('day');
    let k = 0;
    while (k < n) {
      d = d.add(1, 'day');
      if (d.day() !== 0 && d.day() !== 6) k++;
    }
    return d;
  };

  // Patient p-001: 1 upcoming appointment, 2 past appointments.
  addAppt('a-001', 'p-001', 'pr-001', at(nextWorkday(2), '09:00'), 'booked', 'Đau ngực khi gắng sức');
  addAppt('a-002', 'p-001', 'pr-003', at(now.subtract(20, 'day'), '10:00'), 'fulfilled', 'Khám sức khỏe định kỳ');
  addAppt('a-003', 'p-001', 'pr-007', at(now.subtract(45, 'day'), '14:00'), 'cancelled', 'Ngứa da');

  // Today's queue for Dr. Lê Minh Quân (pr-001) and a few other doctors.
  const queue: [string, string, string, Appointment['status']][] = [
    ['p-002', 'pr-001', '08:00', 'fulfilled'],
    ['p-004', 'pr-001', '08:30', 'arrived'],
    ['p-005', 'pr-001', '09:30', 'booked'],
    ['p-006', 'pr-001', '10:30', 'booked'],
    ['p-007', 'pr-001', '14:00', 'booked'],
    ['p-008', 'pr-003', '09:00', 'arrived'],
    ['p-003', 'pr-005', '10:00', 'booked'],
    ['p-002', 'pr-004', '15:00', 'noshow'],
  ];
  queue.forEach(([pat, pid, t, st], i) => addAppt(`a-q${i + 1}`, pat, pid, at(workday, t), st));

  const encounters: Encounter[] = [
    enc('e-001', 'p-002', 'pr-001', workday.hour(8).minute(5), 'finished', 'Tăng huyết áp tái khám', 'a-q1'),
    enc('e-002', 'p-004', 'pr-001', workday.hour(8).minute(40), 'in-progress', 'Hồi hộp, khó thở', 'a-q2'),
    enc('e-003', 'p-008', 'pr-003', workday.hour(9).minute(10), 'in-progress', 'Đau thượng vị', 'a-q6'),
    enc('e-004', 'p-001', 'pr-003', now.subtract(20, 'day').hour(10), 'finished', 'Khám sức khỏe định kỳ', 'a-002'),
    enc('e-005', 'p-002', 'pr-001', now.subtract(60, 'day').hour(9), 'finished', 'Tăng huyết áp'),
    enc('e-006', 'p-005', 'pr-001', workday.hour(9).minute(30), 'arrived', 'Đau đầu kéo dài'),
  ];

  const conditions: Condition[] = [
    cond('c-001', 'p-002', 'I10', 'Tăng huyết áp vô căn', '2024-03-02'),
    cond('c-002', 'p-002', 'E11', 'Đái tháo đường type 2', '2022-08-19'),
    cond('c-003', 'p-001', 'J30', 'Viêm mũi dị ứng', '2023-05-10'),
    cond('c-004', 'p-004', 'I48', 'Rung nhĩ', '2025-01-15'),
  ];
  const allergies: AllergyIntolerance[] = [
    allergy('al-001', 'p-002', 'Penicillin', 'high'),
    allergy('al-002', 'p-001', 'Hải sản', 'low'),
  ];
  const observations: Observation[] = [
    vital('o-001', 'p-002', '8480-6', 'Huyết áp tâm thu', 152, 'mm[Hg]', workday.hour(8).minute(10)),
    vital('o-002', 'p-002', '8462-4', 'Huyết áp tâm trương', 94, 'mm[Hg]', workday.hour(8).minute(10)),
    vital('o-003', 'p-002', '8867-4', 'Nhịp tim', 82, '/min', workday.hour(8).minute(10)),
    vital('o-004', 'p-002', '8310-5', 'Nhiệt độ', 36.8, 'Cel', workday.hour(8).minute(10)),
    vital('o-005', 'p-004', '8867-4', 'Nhịp tim', 118, '/min', workday.hour(8).minute(45)),
    vital('o-006', 'p-004', '59408-5', 'SpO₂', 95, '%', workday.hour(8).minute(45)),
  ];

  const nextTue = monday.add(8, 'day').format('YYYY-MM-DD');
  const nextWed = monday.add(9, 'day').format('YYYY-MM-DD');
  const leaveRequests: LeaveRequest[] = [
    {
      id: 'lr-seed-001',
      versionId: 1,
      scheduleId: 'sch-pr-001',
      practitionerId: 'pr-001',
      practitionerDisplay: 'BS. Lê Minh Quân',
      specialty: 'cardiology',
      fromDate: nextTue,
      toDate: nextTue,
      shift: 'afternoon',
      reason: 'Tham dự Hội thảo Tim mạch Quốc gia',
      status: 'pending',
      requestedBy: 'mock-doctor',
      createdAt: now.subtract(2, 'hour').toISOString(),
      reviewedBy: null,
      reviewedByRole: null,
      reviewedAt: null,
      reviewNote: null,
      blockedSlotsCount: 0,
      freeSlotsCount: 0,
      bookedConflictCount: 0,
    },
    {
      id: 'lr-seed-002',
      versionId: 1,
      scheduleId: 'sch-pr-002',
      practitionerId: 'pr-002',
      practitionerDisplay: 'BS. Phạm Thu Trang',
      specialty: 'cardiology',
      fromDate: nextWed,
      toDate: nextWed,
      shift: 'morning',
      reason: 'Hội chẩn chuyên khoa liên viện',
      status: 'pending',
      requestedBy: 'mock-doctor-2',
      createdAt: now.subtract(5, 'hour').toISOString(),
      reviewedBy: null,
      reviewedByRole: null,
      reviewedAt: null,
      reviewNote: null,
      blockedSlotsCount: 0,
      freeSlotsCount: 0,
      bookedConflictCount: 0,
    },
  ];

  return {
    practitioners,
    roles,
    schedules,
    templates,
    patients,
    slots,
    appointments,
    encounters,
    conditions,
    allergies,
    observations,
    leaveRequests,
  };
}

function enc(
  id: string,
  patient: string,
  pid: string,
  start: Dayjs,
  status: Encounter['status'],
  reason: string,
  appointmentId?: string,
): Encounter {
  return {
    resourceType: 'Encounter',
    id,
    meta: { versionId: '1' },
    status,
    class: { system: 'http://terminology.hl7.org/CodeSystem/v3-ActCode', code: 'AMB', display: 'Ngoại trú' },
    subject: patientRef(patient),
    participant: [{ individual: practitionerRef(pid) }],
    ...(appointmentId ? { appointment: [{ reference: `Appointment/${appointmentId}` }] } : {}),
    period: { start: start.format(), end: status === 'finished' ? start.add(25, 'minute').format() : undefined },
    reasonCode: [{ text: reason }],
  };
}

function cond(id: string, patient: string, code: string, display: string, onset: string): Condition {
  return {
    resourceType: 'Condition',
    id,
    meta: { versionId: '1' },
    subject: { reference: `Patient/${patient}` },
    clinicalStatus: {
      coding: [{ system: 'http://terminology.hl7.org/CodeSystem/condition-clinical', code: 'active' }],
    },
    // the seeded conditions are the patient's underlying conditions (problem list), not a visit's diagnosis
    category: [
      { coding: [{ system: 'http://terminology.hl7.org/CodeSystem/condition-category', code: 'problem-list-item' }] },
    ],
    code: { coding: [{ system: 'http://hl7.org/fhir/sid/icd-10', code, display }], text: display },
    onsetDateTime: onset,
    recordedDate: `${onset}T02:30:00Z`,
  };
}

function allergy(id: string, patient: string, text: string, criticality: 'low' | 'high'): AllergyIntolerance {
  return {
    resourceType: 'AllergyIntolerance',
    id,
    patient: { reference: `Patient/${patient}` },
    code: { text },
    criticality,
    recordedDate: '2024-03-02T02:00:00Z',
  };
}

function vital(
  id: string,
  patient: string,
  code: string,
  display: string,
  value: number,
  unit: string,
  at: Dayjs,
): Observation {
  return {
    resourceType: 'Observation',
    id,
    status: 'final',
    category: [{ coding: [{ code: 'vital-signs' }] }],
    code: { coding: [{ system: 'http://loinc.org', code, display }], text: display },
    subject: { reference: `Patient/${patient}` },
    effectiveDateTime: at.format(),
    valueQuantity: { value, unit },
  };
}
