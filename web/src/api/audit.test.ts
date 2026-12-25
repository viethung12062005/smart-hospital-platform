import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';
import { signInMock } from '@/auth/session';
import { server } from '@/mocks/server';
import {
  createAuditExport,
  downloadAuditExport,
  getAuditExport,
  listBreakGlassReviews,
  reviewBreakGlass,
  searchAuditEvents,
} from './audit';

const FROM = '2026-11-01T00:00:00Z';
const TO = '2026-11-30T00:00:00Z';
const PATIENT_ID = '00000000-0000-4000-8000-000000000001';
const EXPORT_ID = '00000000-0000-4000-8000-000000000002';

describe('audit API (WEB-26)', () => {
  it('sends A1 filters, pagination cursor and authentication', async () => {
    signInMock('dpo');

    server.use(
      http.get('/api/v1/audit/events', ({ request }) => {
        const params = new URL(request.url).searchParams;

        expect(params.get('from')).toBe(FROM);
        expect(params.get('to')).toBe(TO);
        expect(params.get('patientId')).toBe(PATIENT_ID);
        expect(params.get('actor')).toBe('synthetic-doctor');
        expect(params.get('action')).toBe('read,search');
        expect(params.get('outcome')).toBe('success,denied');
        expect(params.get('purposeOfUse')).toBe('TREAT,ETREAT');
        expect(params.get('limit')).toBe('50');
        expect(params.get('cursor')).toBe('opaque-cursor');
        expect(request.headers.get('Authorization')).toMatch(/^Bearer /);

        return HttpResponse.json({
          items: [],
          nextCursor: null,
        });
      }),
    );

    const page = await searchAuditEvents({
      from: FROM,
      to: TO,
      patientId: PATIENT_ID,
      actor: 'synthetic-doctor',
      action: ['read', 'search'],
      outcome: ['success', 'denied'],
      purposeOfUse: ['TREAT', 'ETREAT'],
      limit: 50,
      cursor: 'opaque-cursor',
    });

    expect(page.items).toEqual([]);
    expect(page.nextCursor).toBeNull();
  });

  it('omits unset optional search filters', async () => {
    signInMock('admin');

    server.use(
      http.get('/api/v1/audit/events', ({ request }) => {
        const params = new URL(request.url).searchParams;

        expect([...params.keys()]).toEqual(['from', 'to']);

        return HttpResponse.json({
          items: [],
          nextCursor: null,
        });
      }),
    );

    await searchAuditEvents({ from: FROM, to: TO });
  });

  it('submits an A2 CSV export with the entered purpose', async () => {
    signInMock('dpo');

    const body = {
      from: FROM,
      to: TO,
      patientId: PATIENT_ID,
      format: 'csv' as const,
      purpose: 'Synthetic compliance report',
    };

    server.use(
      http.post('/api/v1/audit/exports', async ({ request }) => {
        expect(await request.json()).toEqual(body);

        return HttpResponse.json({ exportId: EXPORT_ID }, { status: 202 });
      }),
    );

    expect(await createAuditExport(body)).toEqual({
      exportId: EXPORT_ID,
    });
  });

  it('retrieves A3 export state', async () => {
    signInMock('admin');

    server.use(
      http.get('/api/v1/audit/exports/:id', ({ params }) => {
        expect(params.id).toBe(EXPORT_ID);

        return HttpResponse.json({
          exportId: EXPORT_ID,
          status: 'COMPLETED',
          rowCount: 10,
        });
      }),
    );

    expect(await getAuditExport(EXPORT_ID)).toMatchObject({
      status: 'COMPLETED',
      rowCount: 10,
    });
  });

  it('downloads CSV with authentication and an encoded export ID', async () => {
    signInMock('dpo');
    const csv = 'eventId,action\r\nsynthetic-event-001,read\r\n';

    server.use(
      http.get('/api/v1/audit/exports/:id/download', ({ request }) => {
        expect(new URL(request.url).pathname).toBe('/api/v1/audit/exports/synthetic%2Fexport%3Fid/download');
        expect(request.headers.get('Authorization')).toMatch(/^Bearer /);
        expect(request.headers.get('Accept')).toBe('text/csv');
        return new HttpResponse(csv, { headers: { 'Content-Type': 'text/csv' } });
      }),
    );

    const blob = await downloadAuditExport('synthetic/export?id');
    expect(blob).toMatchObject({ type: 'text/csv', size: csv.length });
  });

  it('returns download refusals as API errors', async () => {
    signInMock('admin');

    server.use(
      http.get('/api/v1/audit/exports/:id/download', () =>
        HttpResponse.json({ code: 'not-found', detail: 'Export not found.' }, { status: 404 }),
      ),
    );

    await expect(downloadAuditExport(EXPORT_ID)).rejects.toMatchObject({
      status: 404,
      code: 'not-found',
      message: 'Export not found.',
    });
  });

  it('retrieves pending A5 break-glass reviews', async () => {
    signInMock('dpo');

    const item = {
      id: 'synthetic-bg-001',
      status: 'new',
      version: 2,
      occurredAt: FROM,
      reason: 'Synthetic emergency reason',
    };

    server.use(
      http.get('/api/v1/audit/break-glass', ({ request }) => {
        expect(new URL(request.url).searchParams.get('limit')).toBe('100');
        return HttpResponse.json({ items: [item] });
      }),
    );

    expect(await listBreakGlassReviews()).toEqual([item]);
  });

  it('sends A6 with the displayed version in If-Match', async () => {
    signInMock('dpo');

    server.use(
      http.put('/api/v1/audit/break-glass/:id', async ({ request, params }) => {
        expect(params.id).toBe('synthetic-bg-001');
        expect(request.headers.get('If-Match')).toBe('W/"3"');
        expect(await request.json()).toEqual({
          decision: 'unjustified',
          note: 'Synthetic review note',
        });

        return HttpResponse.json({
          id: 'synthetic-bg-001',
          status: 'acknowledged',
          version: 4,
          decision: 'unjustified',
          note: 'Synthetic review note',
          reviewedBy: 'mock-dpo',
          reviewedAt: TO,
        });
      }),
    );

    const result = await reviewBreakGlass(
      { id: 'synthetic-bg-001', version: 3 },
      {
        decision: 'unjustified',
        note: 'Synthetic review note',
      },
    );

    expect(result.status).toBe('acknowledged');
    expect(result.version).toBe(4);
  });

  it('propagates a stale review version as a 412 error', async () => {
    signInMock('dpo');

    server.use(
      http.put('/api/v1/audit/break-glass/:id', () =>
        HttpResponse.json(
          {
            code: 'version-conflict',
            detail: 'The review version has changed.',
          },
          { status: 412 },
        ),
      ),
    );

    await expect(
      reviewBreakGlass({ id: 'synthetic-bg-001', version: 1 }, { decision: 'justified', note: 'Synthetic note' }),
    ).rejects.toMatchObject({
      status: 412,
      code: 'version-conflict',
    });
  });

  it('propagates forbidden audit access', async () => {
    signInMock('doctor');

    server.use(
      http.get('/api/v1/audit/events', () =>
        HttpResponse.json(
          {
            code: 'forbidden',
            detail: 'Access denied.',
          },
          { status: 403 },
        ),
      ),
    );

    await expect(searchAuditEvents({ from: FROM, to: TO })).rejects.toMatchObject({
      status: 403,
      code: 'forbidden',
    });
  });
});
