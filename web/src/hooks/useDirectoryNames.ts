import type { Appointment, Patient } from '@medplum/fhirtypes';
import { useQueries, useQuery } from '@tanstack/react-query';
import dayjs from 'dayjs';
import { useMemo } from 'react';
import { ApiError } from '@/api/client';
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

// Each missing name is one gateway request (default limit: 600/min, burst 120 per user).
// Name lookups share one FIFO concurrency + token-bucket limiter well below that limit,
// leaving headroom for interactive calls, releasing waiters immediately on abort/unmount,
// and applying a shared cooldown on 429 without uncontrolled retries.
const LOOKUP_BURST = 60;
const LOOKUPS_PER_SECOND = 5;
const LOOKUP_MAX_CONCURRENCY = 6;
const DEFAULT_429_COOLDOWN_MS = 1000;
const MIN_429_COOLDOWN_MS = 200;
const MAX_429_COOLDOWN_MS = 10_000;

interface LookupWaiter {
  readonly signal: AbortSignal;
  readonly resolve: () => void;
  readonly reject: (reason: unknown) => void;
  readonly onAbort: () => void;
}

let lookupTokens = LOOKUP_BURST;
let lookupRefilledAt: number | undefined;
let lookupInFlight = 0;
let lookupCooldownUntil = 0;
let lookupDrainTimer: ReturnType<typeof setTimeout> | undefined;
const lookupWaiters: LookupWaiter[] = [];

function abortError(signal: AbortSignal): unknown {
  return signal.reason ?? new DOMException('The operation was aborted.', 'AbortError');
}

function clearDrainTimer(): void {
  if (lookupDrainTimer !== undefined) {
    clearTimeout(lookupDrainTimer);
    lookupDrainTimer = undefined;
  }
}

function scheduleDrain(delayMs: number): void {
  clearDrainTimer();
  lookupDrainTimer = setTimeout(
    () => {
      lookupDrainTimer = undefined;
      drainLookupQueue();
    },
    Math.max(1, Math.ceil(delayMs)),
  );
}

function refillTokens(now: number): void {
  if (lookupRefilledAt === undefined) {
    lookupRefilledAt = now;
    lookupTokens = Math.max(0, Math.min(LOOKUP_BURST, lookupTokens));
    return;
  }
  if (now < lookupRefilledAt) {
    // Clock moved backward (e.g. fake timers or clock adjustment): rebase without deducting tokens.
    lookupRefilledAt = now;
    lookupCooldownUntil = 0;
    lookupTokens = Math.max(0, Math.min(LOOKUP_BURST, lookupTokens));
    return;
  }
  if (now < lookupCooldownUntil) {
    lookupRefilledAt = now;
    lookupTokens = 0;
    return;
  }
  const effectiveStart = Math.max(lookupRefilledAt, lookupCooldownUntil);
  const elapsedMs = Math.max(0, now - effectiveStart);
  lookupTokens = Math.max(0, Math.min(LOOKUP_BURST, lookupTokens + (elapsedMs / 1000) * LOOKUPS_PER_SECOND));
  lookupRefilledAt = now;
}

function drainLookupQueue(): void {
  if (lookupWaiters.length === 0) {
    clearDrainTimer();
    return;
  }
  const now = performance.now();
  refillTokens(now);

  if (now < lookupCooldownUntil) {
    scheduleDrain(lookupCooldownUntil - now);
    return;
  }

  while (lookupWaiters.length > 0 && lookupInFlight < LOOKUP_MAX_CONCURRENCY && lookupTokens >= 1) {
    const next = lookupWaiters.shift()!;
    next.signal.removeEventListener('abort', next.onAbort);
    if (next.signal.aborted) continue;
    lookupTokens = Math.max(0, lookupTokens - 1);
    lookupInFlight += 1;
    next.resolve();
  }

  if (lookupWaiters.length === 0 || lookupInFlight >= LOOKUP_MAX_CONCURRENCY) {
    clearDrainTimer();
    return;
  }
  const waitMs = ((1 - lookupTokens) / LOOKUPS_PER_SECOND) * 1000;
  scheduleDrain(waitMs);
}

function acquireLookupSlot(signal: AbortSignal): Promise<void> {
  if (signal.aborted) {
    return Promise.reject(abortError(signal));
  }
  const now = performance.now();
  refillTokens(now);
  if (
    lookupWaiters.length === 0 &&
    now >= lookupCooldownUntil &&
    lookupInFlight < LOOKUP_MAX_CONCURRENCY &&
    lookupTokens >= 1
  ) {
    lookupTokens = Math.max(0, lookupTokens - 1);
    lookupInFlight += 1;
    return Promise.resolve();
  }
  return new Promise<void>((resolve, reject) => {
    const waiter: LookupWaiter = {
      signal,
      resolve,
      reject,
      onAbort: () => {
        const idx = lookupWaiters.indexOf(waiter);
        if (idx !== -1) lookupWaiters.splice(idx, 1);
        if (lookupWaiters.length === 0) clearDrainTimer();
        reject(abortError(signal));
      },
    };
    signal.addEventListener('abort', waiter.onAbort, { once: true });
    lookupWaiters.push(waiter);
    drainLookupQueue();
  });
}

function releaseLookupSlot(): void {
  lookupInFlight = Math.max(0, lookupInFlight - 1);
  drainLookupQueue();
}

function noteLookupRateLimited(retryAfterMs?: number): void {
  const now = performance.now();
  refillTokens(now);
  lookupTokens = 0;
  const cooldownMs = Math.min(
    MAX_429_COOLDOWN_MS,
    Math.max(MIN_429_COOLDOWN_MS, retryAfterMs ?? DEFAULT_429_COOLDOWN_MS),
  );
  lookupCooldownUntil = Math.max(lookupCooldownUntil, now + cooldownMs);
  if (lookupWaiters.length > 0) {
    scheduleDrain(lookupCooldownUntil - now);
  }
}

async function fetchPatientWithLimiter(id: string, signal: AbortSignal): Promise<Patient> {
  for (let attempt = 0; attempt < 2; attempt++) {
    await acquireLookupSlot(signal);
    try {
      return await getPatient(id, { signal, retry429: false });
    } catch (err) {
      if (err instanceof ApiError && err.status === 429) {
        noteLookupRateLimited(err.retryAfterMs);
        if (attempt === 0 && !signal.aborted) {
          continue;
        }
      }
      throw err;
    } finally {
      releaseLookupSlot();
    }
  }
  throw new Error('unreachable');
}

/** Resets shared directory lookup limiter state between tests. */
export function resetDirectoryLookupLimiter(): void {
  clearDrainTimer();
  while (lookupWaiters.length > 0) {
    const waiter = lookupWaiters.shift()!;
    waiter.signal.removeEventListener('abort', waiter.onAbort);
    waiter.reject(new DOMException('The operation was aborted.', 'AbortError'));
  }
  lookupTokens = LOOKUP_BURST;
  lookupRefilledAt = undefined;
  lookupInFlight = 0;
  lookupCooldownUntil = 0;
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
      queryFn: ({ signal }: { signal: AbortSignal }) => fetchPatientWithLimiter(id, signal),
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
 * Resolves a practitioner's display name using the loaded directory, falling back to
 * neutral loading/unknown labels rather than opaque IDs.
 */
export function resolvePractitionerLabel(
  inlineDisplay: string | undefined,
  practitionerId: string | undefined,
  directory: PractitionerDirectoryState,
  labels: { readonly loading: string; readonly unknown: string },
): string {
  if (inlineDisplay) return inlineDisplay;
  if (!practitionerId) return labels.unknown;
  const resolved = directory.names.get(practitionerId);
  if (resolved) return resolved;
  return directory.isLoading ? labels.loading : labels.unknown;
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
