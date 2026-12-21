import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';
import { signInMock } from '@/auth/session';
import { server } from '@/mocks/server';
import { searchAppointments } from './scheduling';

function appt(id: string) {
  return { resource: { resourceType: 'Appointment', id, status: 'booked' } };
}

describe('searchAppointments paging (S13)', () => {
  it('follows the Bundle next link until the last page', async () => {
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
        return HttpResponse.json({ resourceType: 'Bundle', type: 'searchset', entry: [appt('a3')] });
      }),
    );
    const result = await searchAppointments({ from: '2026-12-21', to: '2026-12-22' });
    expect(result.map((a) => a.id)).toEqual(['a1', 'a2', 'a3']);
    expect(tokens).toEqual([null, 't2']);
  });
});
