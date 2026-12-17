import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';
import { signInMock } from '@/auth/session';
import { server } from '@/mocks/server';
import { getPatientSummary, searchEncounters, searchVitalSigns } from './clinical';

// The clinical service does not support _sort (09-api-clinical.md); it answers 400 when it is sent.
function bundle(resources: object[]) {
  return { resourceType: 'Bundle', type: 'searchset', entry: resources.map((resource) => ({ resource })) };
}

function rejectSort(path: string, resources: object[], seen: URLSearchParams[]) {
  return http.get(path, ({ request }) => {
    const params = new URL(request.url).searchParams;
    seen.push(params);
    if (params.has('_sort')) {
      return HttpResponse.json({ code: 'validation-failed', detail: '_sort is not supported' }, { status: 400 });
    }
    return HttpResponse.json(bundle(resources));
  });
}

const encounters = [
  { resourceType: 'Encounter', id: 'old', status: 'finished', period: { start: '2026-01-05T01:00:00Z' } },
  { resourceType: 'Encounter', id: 'new', status: 'finished', period: { start: '2026-11-20T02:00:00Z' } },
  { resourceType: 'Encounter', id: 'mid', status: 'finished', period: { start: '2026-06-01T03:00:00Z' } },
];

const observations = [
  { resourceType: 'Observation', id: 'o-old', effectiveDateTime: '2026-01-05T01:10:00Z' },
  { resourceType: 'Observation', id: 'o-new', effectiveDateTime: '2026-11-20T02:10:00Z' },
  { resourceType: 'Observation', id: 'o-mid', effectiveDateTime: '2026-06-01T03:10:00Z' },
];

describe('clinical lists do not send _sort and stay newest first', () => {
  it('searchEncounters', async () => {
    signInMock('doctor');
    const seen: URLSearchParams[] = [];
    server.use(rejectSort('/fhir/Encounter', encounters, seen));
    const out = await searchEncounters({ patient: 'Patient/p-001' });
    expect(seen[0]?.has('_sort')).toBe(false);
    expect(out.map((e) => e.id)).toEqual(['new', 'mid', 'old']);
  });

  it('searchVitalSigns', async () => {
    signInMock('doctor');
    const seen: URLSearchParams[] = [];
    server.use(rejectSort('/fhir/Observation', observations, seen));
    const out = await searchVitalSigns('p-001');
    expect(seen[0]?.has('_sort')).toBe(false);
    expect(out.map((o) => o.id)).toEqual(['o-new', 'o-mid', 'o-old']);
  });

  it('getPatientSummary vitals', async () => {
    signInMock('doctor');
    const seen: URLSearchParams[] = [];
    server.use(
      rejectSort('/fhir/Observation', observations, seen),
      http.get('/fhir/Condition', () => HttpResponse.json(bundle([]))),
      http.get('/fhir/AllergyIntolerance', () => HttpResponse.json(bundle([]))),
    );
    const out = await getPatientSummary('p-001');
    expect(seen[0]?.has('_sort')).toBe(false);
    expect(out.vitals.map((o) => o.id)).toEqual(['o-new', 'o-mid', 'o-old']);
  });
});
