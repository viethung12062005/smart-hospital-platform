import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';
import { signInMock } from '@/auth/session';
import { server } from '@/mocks/server';
import { searchAppointments, searchAppointmentsCapped } from './scheduling';

function appt(id: string) {
  return { resource: { resourceType: 'Appointment', id, status: 'booked' } };
}

describe('searchAppointments paging (S13)', () => {
  it('follows the Bundle next link and deduplicates appointments until the last page', async () => {
    signInMock('nurse');
    const tokens: Array<string | null> = [];
    server.use(
      http.get('/fhir/Appointment', ({ request }) => {
        const token = new URL(request.url).searchParams.get('_page_token');
        tokens.push(token);
        if (!token) {
          return HttpResponse.json({
            resourceType: 'Bundle',
            type: 'searchset',
            link: [{ relation: 'next', url: '/fhir/Appointment?_count=100&_page_token=t2' }],
            entry: [appt('a1'), appt('a2')],
          });
        }
        return HttpResponse.json({ resourceType: 'Bundle', type: 'searchset', entry: [appt('a2'), appt('a3')] });
      }),
    );
    const result = await searchAppointments({ from: '2026-12-21', to: '2026-12-22' });
    expect(result.map((a) => a.id)).toEqual(['a1', 'a2', 'a3']);
    expect(tokens).toEqual([null, 't2']);
  });
});

describe('searchAppointments paging bounds', () => {
  it('stops when a next cursor repeats, including a cycle across pages', async () => {
    signInMock('nurse');
    const cursors: (string | null)[] = [];
    server.use(
      http.get('/fhir/Appointment', ({ request }) => {
        const params = new URL(request.url).searchParams;
        const cursor = params.get('_page_token');
        cursors.push(cursor);
        expect(params.get('_count')).toBe('100');
        expect(params.get('_sort')).toBe('date');
        expect(params.getAll('date')).toEqual(['ge2026-12-21', 'lt2026-12-22']);
        const next = cursor === 'second' ? 'third' : 'second';
        return HttpResponse.json({
          resourceType: 'Bundle',
          type: 'searchset',
          link: [{ relation: 'next', url: `/fhir/Appointment?_page_token=${next}` }],
          entry: [appt(cursor ?? 'first')],
        });
      }),
    );
    const result = await searchAppointments({ from: '2026-12-21', to: '2026-12-22' });
    expect(result.map((a) => a.id)).toEqual(['first', 'second', 'third']);
    expect(cursors).toEqual([null, 'second', 'third']);
  });

  it('fetches at most 20 pages even when more are available', async () => {
    signInMock('nurse');
    let requests = 0;
    server.use(
      http.get('/fhir/Appointment', () => {
        requests++;
        return HttpResponse.json({
          resourceType: 'Bundle',
          type: 'searchset',
          link: [{ relation: 'next', url: `/fhir/Appointment?_page_token=${requests}` }],
          entry: Array.from({ length: 100 }, (_, index) => appt(`a-${requests}-${index}`)),
        });
      }),
    );
    const result = await searchAppointments({ patient: 'Patient/p-001' });
    expect(requests).toBe(20);
    expect(result).toHaveLength(2000);
  });
});

describe('searchAppointmentsCapped', () => {
  // `repeatFrom`: the page from which the server keeps answering with the same next cursor.
  it.each([2, 20])('says the list is incomplete when the cursor repeats on page %i', async (repeatFrom) => {
    signInMock('nurse');
    let requests = 0;
    server.use(
      http.get('/fhir/Appointment', () => {
        requests++;
        const next = Math.min(requests, repeatFrom - 1);
        return HttpResponse.json({
          resourceType: 'Bundle',
          type: 'searchset',
          link: [{ relation: 'next', url: `/fhir/Appointment?_page_token=${next}` }],
          entry: [appt(`a-${requests}`)],
        });
      }),
    );
    const result = await searchAppointmentsCapped({ patient: 'Patient/p-001' });
    expect(requests).toBe(repeatFrom);
    expect(result.truncated).toBe(true);
  });
});
