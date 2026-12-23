import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';
import type { User } from 'oidc-client-ts';
import { signInMock, toSessionUser } from '@/auth/session';
import { setLanguage } from '@/i18n';
import { server } from '@/mocks/server';
import { ApiError, apiRequest, etagOf, NetworkError } from './client';

const url = (p: string) => `${window.location.origin}${p}`;

describe('apiRequest', () => {
  it('sends the token, Accept-Language, Idempotency-Key and If-Match', async () => {
    signInMock('patient');
    setLanguage('en');
    let seen: Headers | undefined;
    server.use(
      http.post(url('/fhir/Appointment/a-1/$cancel'), ({ request }) => {
        seen = request.headers;
        return HttpResponse.json({ resourceType: 'Appointment', id: 'a-1' }, { headers: { ETag: 'W/"2"' } });
      }),
    );
    const res = await apiRequest('/fhir/Appointment/a-1/$cancel', {
      method: 'POST',
      body: { resourceType: 'Parameters' },
      idempotencyKey: 'key-123',
      ifMatch: 'W/"1"',
    });
    setLanguage('vi');
    expect(seen?.get('Authorization')).toMatch(/^Bearer mock\./);
    expect(seen?.get('Accept-Language')).toBe('en');
    expect(seen?.get('Idempotency-Key')).toBe('key-123');
    expect(seen?.get('If-Match')).toBe('W/"1"');
    expect(seen?.get('Content-Type')).toBe('application/fhir+json');
    expect(res.etag).toBe('W/"2"');
  });

  it('sends form-urlencoded for _search', async () => {
    let body = '';
    let type = '';
    server.use(
      http.post(url('/fhir/Patient/_search'), async ({ request }) => {
        body = await request.text();
        type = request.headers.get('Content-Type') ?? '';
        return HttpResponse.json({ resourceType: 'Bundle', type: 'searchset' });
      }),
    );
    await apiRequest('/fhir/Patient/_search', { method: 'POST', form: new URLSearchParams({ name: 'lan' }) });
    expect(type).toBe('application/x-www-form-urlencoded');
    expect(body).toBe('name=lan');
  });

  it('reads an OperationOutcome: code, message, trace ID and suggested slots', async () => {
    server.use(
      http.post(url('/fhir/Appointment/$book'), () =>
        HttpResponse.json(
          {
            resourceType: 'OperationOutcome',
            issue: [
              {
                severity: 'error',
                code: 'conflict',
                diagnostics: 'Giờ khám này không còn trống.',
                details: { coding: [{ code: 'slot-unavailable' }] },
              },
            ],
            extension: [
              {
                url: 'https://shp.example.org/fhir/StructureDefinition/suggested-slots',
                extension: [{ url: 'slot', valueReference: { reference: 'Slot/s-9' } }],
              },
            ],
          },
          { status: 409, headers: { 'X-Request-Id': 'trace-1' } },
        ),
      ),
    );
    const err = await apiRequest('/fhir/Appointment/$book', { method: 'POST', body: {} }).catch((e: unknown) => e);
    expect(err).toBeInstanceOf(ApiError);
    const e = err as ApiError;
    expect(e.status).toBe(409);
    expect(e.code).toBe('slot-unavailable');
    expect(e.message).toBe('Giờ khám này không còn trống.');
    expect(e.traceId).toBe('trace-1');
    expect(e.suggestedSlots).toEqual(['Slot/s-9']);
  });

  it('reads S11 nested complex suggested-slots extension from 409 OperationOutcome', async () => {
    server.use(
      http.post(url('/fhir/Appointment/$book'), () =>
        HttpResponse.json(
          {
            resourceType: 'OperationOutcome',
            issue: [
              {
                severity: 'error',
                code: 'conflict',
                diagnostics: 'Giờ khám này không còn trống.',
                details: { coding: [{ code: 'slot-unavailable' }] },
              },
            ],
            extension: [
              {
                url: 'https://shp.example.org/fhir/StructureDefinition/suggested-slots',
                extension: [
                  {
                    url: 'slot',
                    extension: [
                      { url: 'reference', valueReference: { reference: 'Slot/s-10' } },
                      { url: 'practitioner', valueReference: { reference: 'Practitioner/pr-001' } },
                      { url: 'start', valueInstant: '2026-11-05T02:00:00Z' },
                      { url: 'end', valueInstant: '2026-11-05T02:30:00Z' },
                    ],
                  },
                ],
              },
            ],
          },
          { status: 409 },
        ),
      ),
    );
    const err = await apiRequest('/fhir/Appointment/$book', { method: 'POST', body: {} }).catch((e: unknown) => e);
    expect(err).toBeInstanceOf(ApiError);
    const e = err as ApiError;
    expect(e.suggestedSlots).toEqual(['Slot/s-10']);
    expect(e.suggestedSlotDetails).toEqual([
      {
        reference: 'Slot/s-10',
        practitioner: 'Practitioner/pr-001',
        start: '2026-11-05T02:00:00Z',
        end: '2026-11-05T02:30:00Z',
      },
    ]);
  });

  it('reads Problem Details for /api', async () => {
    server.use(
      http.get(url('/api/v1/me'), () =>
        HttpResponse.json(
          {
            type: 'x',
            title: 'unauthenticated',
            status: 401,
            code: 'unauthenticated',
            detail: 'Chưa đăng nhập',
          },
          { status: 401 },
        ),
      ),
    );
    const e = (await apiRequest('/api/v1/me').catch((x: unknown) => x)) as ApiError;
    expect(e.code).toBe('unauthenticated');
    expect(e.message).toBe('Chưa đăng nhập');
  });

  it('reports a distinct network error', async () => {
    server.use(http.get(url('/api/v1/me'), () => HttpResponse.error()));
    await expect(apiRequest('/api/v1/me')).rejects.toBeInstanceOf(NetworkError);
  });

  it('builds an ETag from meta.versionId', () => {
    expect(etagOf({ resourceType: 'Appointment', meta: { versionId: '3' } } as never)).toBe('W/"3"');
    expect(etagOf(undefined)).toBeUndefined();
  });

  it('transparently retries 429 Too Many Requests on GET up to 2 times', async () => {
    let attempts = 0;
    server.use(
      http.get(url('/api/v1/me'), () => {
        attempts += 1;
        if (attempts === 1) {
          return HttpResponse.json(
            { code: 'rate-limit-exceeded', detail: 'Too many requests' },
            { status: 429, headers: { 'Retry-After': '0' } },
          );
        }
        return HttpResponse.json({ sub: 'mock-patient', roles: ['patient'], name: 'Nguyễn Thị Lan' });
      }),
    );
    const res = await apiRequest<{ name: string }>('/api/v1/me');
    expect(attempts).toBe(2);
    expect(res.data.name).toBe('Nguyễn Thị Lan');
  });

  it('does not retry 429 when retry429 is false and exposes Retry-After on ApiError', async () => {
    let attempts = 0;
    server.use(
      http.get(url('/fhir/Patient/p-429'), () => {
        attempts += 1;
        return HttpResponse.json(
          { code: 'rate-limit-exceeded', detail: 'Too many requests' },
          { status: 429, headers: { 'Retry-After': '2' } },
        );
      }),
    );
    const err = await apiRequest('/fhir/Patient/p-429', { retry429: false }).catch((e: unknown) => e);
    expect(attempts).toBe(1);
    expect(err).toBeInstanceOf(ApiError);
    expect((err as ApiError).status).toBe(429);
    expect((err as ApiError).retryAfterMs).toBe(2000);
  });

  it('never falls back to a UUID sub as the user display name in toSessionUser', () => {
    const tokenPayload = btoa(JSON.stringify({ sub: '3323aa85-4b77-4dd1-851e-32c13b2e5f25', roles: ['patient'] }));
    const fakeToken = `h.${tokenPayload}.s`;
    const uuidOnlyUser = {
      access_token: fakeToken,
      profile: {
        sub: '3323aa85-4b77-4dd1-851e-32c13b2e5f25',
      },
    } as unknown as User;
    expect(toSessionUser(uuidOnlyUser).name).toBe('Tài khoản mới');

    const emailUser = {
      access_token: fakeToken,
      profile: {
        sub: '3323aa85-4b77-4dd1-851e-32c13b2e5f25',
        preferred_username: '3323aa85-4b77-4dd1-851e-32c13b2e5f25',
        email: 'lan.nguyen@shp.local',
      },
    } as unknown as User;
    expect(toSessionUser(emailUser).name).toBe('lan.nguyen');
  });
});
