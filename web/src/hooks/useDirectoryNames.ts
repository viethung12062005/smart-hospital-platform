import type { Appointment, Patient } from '@medplum/fhirtypes';
import { useQueries, useQuery } from '@tanstack/react-query';
import dayjs from 'dayjs';
import { useMemo } from 'react';
import { getPatient, searchPractitioners } from '@/api/clinical';
import { formatBirthDate, formatName, refId } from '@/api/fhir';
import { participantName, participantRef } from '@/api/scheduling';

export interface PatientSummaryProfile {
  readonly id: string;
  readonly name: string;
  readonly mrn?: string;
  readonly gender?: string;
  readonly birthDate?: string;
  readonly age?: number;
  readonly phone?: string;
}

function toPatientSummary(p: Patient): PatientSummaryProfile | undefined {
  if (!p.id) return undefined;
  const name = formatName(p.name);
  if (!name) return undefined;
  const mrn = p.identifier?.find((i) => i.system === 'urn:shp:mrn')?.value;
  const birthDate = formatBirthDate(p.birthDate) || undefined;
  const age = p.birthDate ? Math.max(0, dayjs().diff(dayjs(p.birthDate), 'year')) : undefined;
  const phone = p.telecom?.find((t) => t.system === 'phone')?.value;
  const genderMap: Record<string, string> = { male: 'Nam', female: 'Nữ', other: 'Khác', unknown: 'Chưa rõ' };
  const gender = p.gender ? (genderMap[p.gender] ?? p.gender) : undefined;
  return { id: p.id, name, mrn, gender, birthDate, age, phone };
}

// Each missing name is one gateway request (limit: 600/min, burst 120). Name lookups share one token
// bucket that stays well below it, so a long list fills in gradually and leaves room for other calls.
const LOOKUP_BURST = 60;
const LOOKUPS_PER_SECOND = 5;
let lookupTokens = LOOKUP_BURST;
let lookupRefilledAt = performance.now();

async function waitForLookupSlot(signal: AbortSignal): Promise<void> {
  for (;;) {
    signal.throwIfAborted();
    const now = performance.now();
    lookupTokens = Math.min(LOOKUP_BURST, lookupTokens + ((now - lookupRefilledAt) / 1000) * LOOKUPS_PER_SECOND);
    lookupRefilledAt = now;
    if (lookupTokens >= 1) {
      lookupTokens -= 1;
      return;
    }
    const waitMs = ((1 - lookupTokens) / LOOKUPS_PER_SECOND) * 1000;
    await new Promise((resolve) => setTimeout(resolve, waitMs));
  }
}

export interface PractitionerDirectoryState {
  readonly names: ReadonlyMap<string, string>;
  readonly isLoading: boolean;
}

/**
 * Fetches practitioner directory once (cached 5 min) and exposes its loading state so callers
 * can show a loading placeholder instead of an opaque fallback while names are still in flight.
 */
export function usePractitionerDirectory(enabled = true): PractitionerDirectoryState {
  const query = useQuery({
    queryKey: ['practitioners'],
    queryFn: searchPractitioners,
    enabled,
    staleTime: 5 * 60_000,
  });
  const names = useMemo(() => {
    const map = new Map<string, string>();
    for (const p of query.data ?? []) {
      if (p.id) {
        const name = formatName(p.name);
        if (name) map.set(p.id, name);
      }
    }
    return map;
  }, [query.data]);
  return { names, isLoading: enabled && query.isPending };
}

/**
 * Fetches practitioner directory once (cached 5 min) so Appointment rows without `actor.display`
 * still display real doctor names instead of blank cells.
 */
export function usePractitionerNames(enabled = true): ReadonlyMap<string, string> {
  return usePractitionerDirectory(enabled).names;
}

/**
 * Batch-resolves full patient summary demographics (name, MRN, gender, DOB/age, phone) by patient IDs.
 */
export function usePatientProfilesById(
  patientIds: readonly string[],
  enabled = true,
): ReadonlyMap<string, PatientSummaryProfile> {
  const ids = useMemo(() => {
    if (!enabled) return [];
    const unique = new Set<string>();
    for (const id of patientIds) {
      if (id) unique.add(id);
    }
    return [...unique];
  }, [patientIds, enabled]);

  const queries = useQueries({
    queries: ids.map((id) => ({
      queryKey: ['patient-name', id],
      queryFn: async ({ signal }: { signal: AbortSignal }) => {
        await waitForLookupSlot(signal);
        return getPatient(id);
      },
      staleTime: 5 * 60_000,
      retry: false,
    })),
  });

  return useMemo(() => {
    const map = new Map<string, PatientSummaryProfile>();
    ids.forEach((id, idx) => {
      const p = queries[idx]?.data;
      if (p) {
        const summary = toPatientSummary(p);
        if (summary) map.set(id, summary);
      }
    });
    return map;
  }, [ids, queries]);
}

/**
 * Batch-resolves patient names for an arbitrary list of patient IDs.
 */
export function usePatientNamesById(patientIds: readonly string[], enabled = true): ReadonlyMap<string, string> {
  const profiles = usePatientProfilesById(patientIds, enabled);
  return useMemo(() => {
    const map = new Map<string, string>();
    for (const [id, profile] of profiles.entries()) {
      map.set(id, profile.name);
    }
    return map;
  }, [profiles]);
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
    return [...unique];
  }, [appointments, enabled]);

  return usePatientNamesById(ids, enabled);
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
