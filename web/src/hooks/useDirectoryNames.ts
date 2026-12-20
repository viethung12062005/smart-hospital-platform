import type { Appointment } from '@medplum/fhirtypes';
import { useQueries, useQuery } from '@tanstack/react-query';
import { useMemo } from 'react';
import { getPatient, searchPractitioners } from '@/api/clinical';
import { formatName, refId } from '@/api/fhir';
import { participantName, participantRef } from '@/api/scheduling';

/**
 * Fetches practitioner directory once (cached 5 min) so Appointment rows without `actor.display`
 * still display real doctor names instead of blank cells.
 */
export function usePractitionerNames(enabled = true): ReadonlyMap<string, string> {
  const query = useQuery({
    queryKey: ['practitioners'],
    queryFn: searchPractitioners,
    enabled,
    staleTime: 5 * 60_000,
  });
  return useMemo(() => {
    const map = new Map<string, string>();
    for (const p of query.data ?? []) {
      if (p.id) {
        const name = formatName(p.name);
        if (name) map.set(p.id, name);
      }
    }
    return map;
  }, [query.data]);
}

/**
 * Batch-resolves patient names for appointments whose `Patient` participant lacks `actor.display`.
 * Uses `retry: false` so any 403/404 unlinked patient silently falls back without surfacing errors.
 */
export function usePatientNames(appointments: readonly Appointment[], enabled = true): ReadonlyMap<string, string> {
  const ids = useMemo(() => {
    if (!enabled) return [];
    const unique = new Set<string>();
    for (const a of appointments) {
      if (participantName(a, 'Patient')) continue;
      const id = refId(participantRef(a, 'Patient'));
      if (id) unique.add(id);
    }
    return [...unique].slice(0, 30);
  }, [appointments, enabled]);

  const queries = useQueries({
    queries: ids.map((id) => ({
      queryKey: ['patient-name', id],
      queryFn: () => getPatient(id),
      staleTime: 5 * 60_000,
      retry: false,
    })),
  });

  return useMemo(() => {
    const map = new Map<string, string>();
    ids.forEach((id, idx) => {
      const p = queries[idx]?.data;
      if (p) {
        const name = formatName(p.name);
        if (name) map.set(id, name);
      }
    });
    return map;
  }, [ids, queries]);
}

/**
 * Resolves a participant display name with graceful fallback:
 * 1) `actor.display` on the FHIR Appointment if populated
 * 2) Directory lookup from `names` map (`usePatientNames` / `usePractitionerNames`)
 * 3) Short readable ID fallback so links and table cells are never blank.
 */
export function resolveParticipantName(
  appt: Appointment,
  type: 'Patient' | 'Practitioner',
  names?: ReadonlyMap<string, string>,
): string {
  const inline = participantName(appt, type);
  if (inline) return inline;
  const id = refId(participantRef(appt, type));
  if (id) {
    const resolved = names?.get(id);
    if (resolved) return resolved;
    return `${type === 'Patient' ? 'BN' : 'BS'} #${id.slice(-6)}`;
  }
  return '';
}
