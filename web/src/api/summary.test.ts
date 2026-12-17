import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';
import { signInMock } from '@/auth/session';
import { server } from '@/mocks/server';
import { summarizePatient } from './ai';
import { ApiError } from './client';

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
