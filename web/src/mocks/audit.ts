import { http, HttpResponse } from 'msw';
import { decodeJwtPayload, rolesFromClaims } from '@/auth/roles';
import { AUDIT_ACTIONS, AUDIT_OUTCOMES, AUDIT_PURPOSES } from '@/api/auditConstants';

import type { AuditRecord, AuditExportRequest, PendingBreakGlassReview } from '@/api/audit';
import {
  auditPermissions,
  auditRangeProblem,
  validAuditPatientId,
  validExportPurpose,
  validReviewNote,
} from '@/pages/staff/auditValidation';

const BASE = '/api/v1/audit';

const PATIENT_ID = '00000000-0000-4000-8000-000000000001';

const OTHER_PATIENT_ID = '00000000-0000-4000-8000-000000000002';

const HOUR = 3_600_000;

function caller(request: Request) {
  const auth = request.headers.get('Authorization');

  if (!auth?.startsWith('Bearer ')) return undefined;

  try {
    const claims = decodeJwtPayload(auth.slice(7));

    const roles = rolesFromClaims(claims);

    return {
      sub: String(claims['sub'] ?? ''),
      roles,
      ...auditPermissions(roles),
    };
  } catch {
    return undefined;
  }
}

function problem(request: Request, status: number, code: string) {
  const english = request.headers.get('Accept-Language')?.startsWith('en');

  const messages: Record<string, [string, string]> = {
    unauthenticated: ['Chưa đăng nhập.', 'Not authenticated.'],
    forbidden: ['Bạn không có quyền thực hiện thao tác này.', 'Access denied.'],
    'validation-failed': ['Dữ liệu không hợp lệ.', 'Invalid request.'],
    'not-found': ['Không tìm thấy.', 'Not found.'],
    'invalid-state-transition': ['Trạng thái không cho phép thực hiện thao tác.', 'Invalid state transition.'],
    'version-conflict': ['Phiên bản đã thay đổi.', 'The version has changed.'],
    'precondition-required': ['Thiếu điều kiện phiên bản.', 'A version precondition is required.'],
    'rate-limit-exceeded': ['Đã vượt quá giới hạn yêu cầu.', 'The request limit has been exceeded.'],
  };

  const message = messages[code]?.[english ? 1 : 0] ?? code;

  return HttpResponse.json(
    {
      type: `https://shp.example.org/problems/${code}`,
      title: message,
      detail: message,
      status,
      code,
    },
    {
      status,
      headers: {
        'Content-Type': 'application/problem+json',
        'Cache-Control': 'no-store',
      },
    },
  );
}

function seedEvents(): AuditRecord[] {
  const now = Date.now();

  return [
    {
      eventId: '00000000-0000-4000-8000-000000000101',
      occurredAt: new Date(now - HOUR).toISOString(),
      service: 'clinical',
      actor: {
        subject: 'synthetic-doctor-001',
        role: 'doctor',
        fhirUser: 'Practitioner/synthetic-001',
      },
      patientId: PATIENT_ID,
      resource: `Patient/${PATIENT_ID}`,
      action: 'read',
      outcome: 'success',
      purposeOfUse: 'TREAT',
      client: {
        ip: '192.0.2.0',
      },
    },
    {
      eventId: '00000000-0000-4000-8000-000000000102',
      occurredAt: new Date(now - 2 * HOUR).toISOString(),
      service: 'clinical',
      actor: {
        subject: 'synthetic-doctor-002',
        role: 'doctor',
        fhirUser: 'Practitioner/synthetic-002',
      },
      patientId: PATIENT_ID,
      resource: `Patient/${PATIENT_ID}`,
      action: 'break-glass-start',
      outcome: 'success',
      purposeOfUse: 'ETREAT',
      reason: 'Synthetic emergency access reason.',
    },
    {
      eventId: '00000000-0000-4000-8000-000000000103',
      occurredAt: new Date(now - 3 * HOUR).toISOString(),
      service: 'clinical',
      actor: {
        subject: 'synthetic-nurse-001',
        role: 'nurse',
      },
      patientId: OTHER_PATIENT_ID,
      resource: `Patient/${OTHER_PATIENT_ID}`,
      action: 'update',
      outcome: 'success',
      purposeOfUse: 'TREAT',
    },
    {
      eventId: '00000000-0000-4000-8000-000000000104',
      occurredAt: new Date(now - 4 * HOUR).toISOString(),
      service: 'clinical',
      actor: {
        subject: 'synthetic-doctor-003',
        role: 'doctor',
      },
      patientId: OTHER_PATIENT_ID,
      resource: `Patient/${OTHER_PATIENT_ID}`,
      action: 'read',
      outcome: 'denied',
    },
  ];
}

function seedReviews(): PendingBreakGlassReview[] {
  return [
    {
      id: 'synthetic-bg-001',
      patientId: PATIENT_ID,
      actorSubject: 'synthetic-doctor-002',
      practitionerRef: 'Practitioner/synthetic-002',
      occurredAt: new Date(Date.now() - 2 * HOUR).toISOString(),
      status: 'new',
      version: 1,
      reason: 'Synthetic emergency access reason.',
    },
    {
      id: 'synthetic-bg-002',
      patientId: OTHER_PATIENT_ID,
      actorSubject: 'synthetic-doctor-003',
      practitionerRef: 'Practitioner/synthetic-003',
      occurredAt: new Date(Date.now() - 5 * HOUR).toISOString(),
      status: 'new',
      version: 1,
      reason: 'Synthetic urgent treatment scenario.',
    },
  ];
}

interface MockExport {
  readonly id: string;
  readonly owner: string;
  readonly request: AuditExportRequest;
  readonly hideReason: boolean;
  readonly createdAt: number;
  polls: number;
}

let events = seedEvents();
let reviews = seedReviews();

const exportsById = new Map<string, MockExport>();

export function resetAuditMock(): void {
  events = seedEvents();
  reviews = seedReviews();
  exportsById.clear();
}

function redactReason<T extends { readonly reason?: string | null }>(item: T, canSeeReason: boolean) {
  if (canSeeReason) return item;

  const result: Omit<T, 'reason'> & {
    reason?: string | null;
  } = { ...item };

  delete result.reason;

  return result;
}

function allowedFilter(filter: string | null, allowed: readonly string[]): boolean {
  return filter === null || filter.split(',').every((value) => allowed.includes(value));
}

function matchesFilter(filter: string | null, value: string | undefined): boolean {
  return filter === null || (!!value && filter.split(',').includes(value));
}

function ownedExport(request: Request, id: string) {
  const me = caller(request);
  if (!me) return problem(request, 401, 'unauthenticated');
  if (!me.canExport) return problem(request, 403, 'forbidden');

  const job = exportsById.get(id);
  if (!job || job.owner !== me.sub) return problem(request, 404, 'not-found');

  if ((job.request.patientId && !me.canFilterPatient) || (!job.hideReason && !me.canSeeReason)) {
    return problem(request, 403, 'forbidden');
  }

  return job;
}

function exportRecords(job: MockExport) {
  const { from, to, patientId } = job.request;
  return events.filter((event) => {
    const at = Date.parse(event.occurredAt);
    return at >= Date.parse(from) && at <= Date.parse(to) && (!patientId || event.patientId === patientId);
  });
}

function exportExpiry(job: MockExport) {
  return job.createdAt + 7 * 86_400_000;
}

export const auditHandlers = [
  http.get(`${BASE}/events`, ({ request }) => {
    const me = caller(request);

    if (!me) return problem(request, 401, 'unauthenticated');

    if (!me.canAccess) {
      return problem(request, 403, 'forbidden');
    }

    const qs = new URL(request.url).searchParams;
    const from = qs.get('from') ?? '';
    const to = qs.get('to') ?? '';
    const patientId = qs.get('patientId');
    const actor = qs.get('actor');
    const action = qs.get('action');
    const outcome = qs.get('outcome');
    const purpose = qs.get('purposeOfUse');

    const limit = Number(qs.get('limit') ?? 50);
    const offset = Number(qs.get('cursor') ?? 0);

    if (patientId && !me.canFilterPatient) {
      return problem(request, 403, 'forbidden');
    }

    if (
      auditRangeProblem(from, to, 90) ||
      (patientId && !validAuditPatientId(patientId)) ||
      !allowedFilter(action, AUDIT_ACTIONS) ||
      !allowedFilter(outcome, AUDIT_OUTCOMES) ||
      !allowedFilter(purpose, AUDIT_PURPOSES) ||
      !Number.isInteger(limit) ||
      limit < 1 ||
      limit > 200 ||
      !Number.isInteger(offset) ||
      offset < 0
    ) {
      return problem(request, 400, 'validation-failed');
    }

    const filtered = events
      .filter((event) => {
        const at = Date.parse(event.occurredAt);

        return (
          at >= Date.parse(from) &&
          at <= Date.parse(to) &&
          (!patientId || event.patientId === patientId) &&
          (!actor || event.actor.subject === actor || event.actor.fhirUser === actor) &&
          matchesFilter(action, event.action) &&
          matchesFilter(outcome, event.outcome) &&
          matchesFilter(purpose, event.purposeOfUse)
        );
      })
      .sort((a, b) => b.occurredAt.localeCompare(a.occurredAt));

    const items = filtered.slice(offset, offset + limit).map((event) => redactReason(event, me.canSeeReason));

    return HttpResponse.json({
      items,
      nextCursor: offset + limit < filtered.length ? String(offset + limit) : null,
    });
  }),

  http.post(`${BASE}/exports`, async ({ request }) => {
    const me = caller(request);

    if (!me) return problem(request, 401, 'unauthenticated');

    if (!me.canExport) {
      return problem(request, 403, 'forbidden');
    }

    const body = (await request.json()) as AuditExportRequest;

    if (body.patientId && !me.canFilterPatient) {
      return problem(request, 403, 'forbidden');
    }

    if (
      auditRangeProblem(body.from, body.to, 366) ||
      body.format !== 'csv' ||
      typeof body.purpose !== 'string' ||
      !validExportPurpose(body.purpose) ||
      (body.patientId && !validAuditPatientId(body.patientId))
    ) {
      return problem(request, 400, 'validation-failed');
    }

    const active = [...exportsById.values()].filter((job) => job.owner === me.sub && job.polls < 2);

    if (active.length >= 3) {
      return problem(request, 429, 'rate-limit-exceeded');
    }

    const id = crypto.randomUUID();

    exportsById.set(id, {
      id,
      owner: me.sub,
      request: body,
      hideReason: !me.canSeeReason,
      createdAt: Date.now(),
      polls: 0,
    });

    return HttpResponse.json({ exportId: id }, { status: 202 });
  }),

  http.get(`${BASE}/exports/:id`, ({ request, params }) => {
    const job = ownedExport(request, String(params.id));
    if (job instanceof Response) return job;

    const expiresAt = exportExpiry(job);

    if (Date.now() >= expiresAt) {
      return HttpResponse.json({
        exportId: job.id,
        status: 'EXPIRED',
      });
    }

    const status = job.polls === 0 ? 'PENDING' : job.polls === 1 ? 'RUNNING' : 'COMPLETED';

    job.polls += 1;

    return HttpResponse.json({
      exportId: job.id,
      status,
      expiresAt: new Date(expiresAt).toISOString(),
      rowCount: status === 'COMPLETED' ? exportRecords(job).length : null,
    });
  }),

  http.get(`${BASE}/exports/:id/download`, ({ request, params }) => {
    const job = ownedExport(request, String(params.id));
    if (job instanceof Response) return job;
    if (Date.now() >= exportExpiry(job)) return problem(request, 404, 'not-found');
    if (job.polls < 3) return problem(request, 409, 'invalid-state-transition');

    const header = ['eventId', 'occurredAt', 'service', 'actor', 'action', 'outcome', 'resource'];
    if (!job.hideReason) header.push('reason');

    const rows = exportRecords(job).map((event) => {
      const row = [
        event.eventId,
        event.occurredAt,
        event.service,
        event.actor.subject,
        event.action,
        event.outcome,
        event.resource,
      ];
      if (!job.hideReason) row.push(event.reason ?? '');
      return row;
    });
    const csv = [header, ...rows]
      .map((row) => row.map((value) => `"${value.replaceAll('"', '""')}"`).join(','))
      .join('\r\n');

    return new HttpResponse(csv, {
      headers: {
        'Content-Type': 'text/csv; charset=utf-8',
        'Content-Disposition': 'attachment; filename="audit-export.csv"',
        'Cache-Control': 'no-store',
      },
    });
  }),

  http.get(`${BASE}/break-glass`, ({ request }) => {
    const me = caller(request);

    if (!me) return problem(request, 401, 'unauthenticated');

    if (!me.canAccess) {
      return problem(request, 403, 'forbidden');
    }

    const qs = new URL(request.url).searchParams;
    const limit = Number(qs.get('limit') ?? 100);

    if (!Number.isInteger(limit) || limit < 1 || limit > 200) {
      return problem(request, 400, 'validation-failed');
    }

    return HttpResponse.json({
      items: reviews.slice(0, limit).map((session) => redactReason(session, me.canSeeReason)),
    });
  }),

  http.put(`${BASE}/break-glass/:id`, async ({ request, params }) => {
    const me = caller(request);

    if (!me) return problem(request, 401, 'unauthenticated');

    if (!me.canReview) {
      return problem(request, 403, 'forbidden');
    }

    const id = String(params.id);
    const session = reviews.find((item) => item.id === id);

    if (!session) {
      return problem(request, 404, 'not-found');
    }

    const version = request.headers.get('If-Match');

    if (!version) {
      return problem(request, 428, 'precondition-required');
    }

    if (version !== `W/"${session.version}"`) {
      return problem(request, 412, 'version-conflict');
    }

    const body = (await request.json()) as {
      decision: string;
      note: string;
    };

    if (
      !['justified', 'unjustified'].includes(body.decision) ||
      typeof body.note !== 'string' ||
      !validReviewNote(body.note)
    ) {
      return problem(request, 400, 'validation-failed');
    }

    if (!reviews.some((item) => item.id === id)) {
      return problem(request, 409, 'invalid-state-transition');
    }

    reviews = reviews.filter((item) => item.id !== id);

    return HttpResponse.json(
      {
        id,
        status: 'acknowledged',
        version: session.version + 1,
        decision: body.decision,
        note: body.note.trim(),
        reviewedBy: me.sub,
        reviewedAt: new Date().toISOString(),
      },
      {
        headers: {
          ETag: `W/"${session.version + 1}"`,
          'Cache-Control': 'no-store',
        },
      },
    );
  }),

  http.get(`${BASE}/my-access-log`, ({ request }) => {
    const me = caller(request);
    if (!me) return problem(request, 401, 'unauthenticated');
    if (!me.roles.includes('patient')) return problem(request, 403, 'forbidden');

    const qs = new URL(request.url).searchParams;
    for (const key of qs.keys()) {
      if (key !== 'limit' && key !== 'cursor') {
        return problem(request, 400, 'unsupported-parameter');
      }
    }

    const limit = Number(qs.get('limit') ?? 20);
    const offset = Number(qs.get('cursor') ?? 0);
    if (!Number.isInteger(limit) || limit < 1 || limit > 100 || !Number.isInteger(offset) || offset < 0) {
      return problem(request, 400, 'validation-failed');
    }

    const mockItems = [
      {
        occurredAt: '2026-12-22T02:02:00Z',
        actorRole: 'doctor',
        actorName: 'BS. Nguyễn Minh Anh',
        department: 'Tim mạch',
        action: 'read',
        purposeOfUse: 'TREAT',
        emergencyAccess: false,
        dpoReviewStatus: null,
      },
      {
        occurredAt: '2026-12-20T08:15:00Z',
        actorRole: 'doctor',
        actorName: 'BS. Trần Quốc Bảo',
        department: 'Cấp cứu',
        action: 'break-glass-start',
        purposeOfUse: 'ETREAT',
        emergencyAccess: true,
        dpoReviewStatus: 'pending',
      },
    ];

    const pageItems = mockItems.slice(offset, offset + limit);
    return HttpResponse.json(
      {
        items: pageItems,
        nextCursor: offset + limit < mockItems.length ? String(offset + limit) : null,
      },
      { headers: { 'Cache-Control': 'no-store' } },
    );
  }),
];
