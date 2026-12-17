import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';
import { signInMock } from '@/auth/session';
import { server } from '@/mocks/server';
import { summarizePatient } from './ai';
import { ApiError } from './client';
import { readSummarySource } from './summarySources';

const URL = '/api/v1/ai/patients/:id/summary';
const KEY = 'web32-test-key';

const RESULT = {
  generatedAt: '2026-12-17T08:00:00Z',
  label: 'Do AI tạo, cần bác sĩ kiểm tra',
  sections: {
    chronicConditions: [
      {
        text: 'Tăng huyết áp',
        sources: ['Condition/c-001'],
      },
    ],
    allergies: [],
    recentVisits: [],
    abnormalResults: [],
  },
};

describe('AI4 patient record summary', () => {
  it('sends the patient ID, token and idempotency key', async () => {
    signInMock('doctor');

    let headers: Headers | undefined;
    let patientId: string | undefined;
    let body: unknown;

    server.use(
      http.post(URL, async ({ request, params }) => {
        headers = request.headers;
        patientId = String(params.id);
        body = await request.json();

        return HttpResponse.json(RESULT);
      }),
    );

    const result = await summarizePatient('p-002', KEY);

    expect(patientId).toBe('p-002');
    expect(headers?.get('Authorization')).toMatch(/^Bearer /);
    expect(headers?.get('Idempotency-Key')).toBe(KEY);
    expect(headers?.get('Accept-Language')).toBe('vi');
    expect(body).toEqual({});
    expect(result).toEqual(RESULT);
  });

  it('accepts an AI response without mode', async () => {
    signInMock('doctor');

    server.use(http.post(URL, () => HttpResponse.json(RESULT)));

    const result = await summarizePatient('p-002', KEY);

    expect(result.mode).toBeUndefined();
    expect(result.label).toBe(RESULT.label);
  });

  it('returns structured-timeline when all models fail', async () => {
    signInMock('doctor');

    server.use(
      http.post(URL, () =>
        HttpResponse.json({
          ...RESULT,
          mode: 'structured-timeline',
        }),
      ),
    );

    const result = await summarizePatient('p-002', KEY);

    expect(result.mode).toBe('structured-timeline');
  });

  it('preserves the server permission error', async () => {
    signInMock('doctor');

    server.use(
      http.post(URL, () =>
        HttpResponse.json(
          {
            code: 'no-care-relationship',
            detail: 'Access denied',
          },
          { status: 403 },
        ),
      ),
    );

    await expect(summarizePatient('p-003', KEY)).rejects.toMatchObject({
      status: 403,
      code: 'no-care-relationship',
    });
  });

  it('does not convert HTTP errors into structured fallback', async () => {
    signInMock('doctor');

    server.use(
      http.post(URL, () => HttpResponse.json({ code: 'ai-unavailable', detail: 'Unavailable' }, { status: 503 })),
    );

    await expect(summarizePatient('p-002', KEY)).rejects.toBeInstanceOf(ApiError);
  });
});

describe('readSummarySource', () => {
  const bundle = (resources: unknown[], next?: string) =>
    HttpResponse.json({
      resourceType: 'Bundle',
      type: 'searchset',
      ...(next ? { link: [{ relation: 'next', url: next }] } : {}),
      entry: resources.map((resource) => ({ resource })),
    });

  it('reads a Condition by ID', async () => {
    signInMock('doctor');
    const condition = { resourceType: 'Condition', id: 'c-1', subject: { reference: 'Patient/p-002' } };
    server.use(
      http.get('/fhir/Condition/:id', ({ params }) => (params.id === 'c-1' ? HttpResponse.json(condition) : undefined)),
    );

    await expect(readSummarySource('p-002', { type: 'Condition', id: 'c-1' })).resolves.toEqual(condition);
  });

  it('reads an Observation by ID', async () => {
    signInMock('doctor');
    const observation = {
      resourceType: 'Observation',
      id: 'o-1',
      status: 'final',
      subject: { reference: 'Patient/p-002' },
    };
    server.use(http.get('/fhir/Observation/:id', () => HttpResponse.json(observation)));

    await expect(readSummarySource('p-002', { type: 'Observation', id: 'o-1' })).resolves.toEqual(observation);
  });

  it('follows next links to find an AllergyIntolerance', async () => {
    signInMock('doctor');
    const allergy = { resourceType: 'AllergyIntolerance', id: 'a-2', patient: { reference: 'Patient/p-002' } };
    const pages: string[] = [];
    server.use(
      http.get('/fhir/AllergyIntolerance', ({ request }) => {
        const url = new globalThis.URL(request.url);
        pages.push(url.search);
        if (url.searchParams.get('page') === '2') {
          return bundle([allergy]);
        }
        return bundle(
          [{ resourceType: 'AllergyIntolerance', id: 'a-1', patient: { reference: 'Patient/p-002' } }],
          `${url.origin}/fhir/AllergyIntolerance?patient=Patient/p-002&page=2`,
        );
      }),
    );

    await expect(readSummarySource('p-002', { type: 'AllergyIntolerance', id: 'a-2' })).resolves.toEqual(allergy);
    expect(pages).toHaveLength(2);
  });

  it('rejects a record that belongs to another patient', async () => {
    signInMock('doctor');
    server.use(
      http.get('/fhir/Condition/:id', () =>
        HttpResponse.json({ resourceType: 'Condition', id: 'c-9', subject: { reference: 'Patient/p-003' } }),
      ),
    );

    await expect(readSummarySource('p-002', { type: 'Condition', id: 'c-9' })).rejects.toMatchObject({
      status: 404,
      code: 'source-not-found',
    });
  });
});
