import { useEffect, useState, useSyncExternalStore } from 'react';

/**
 * Break-glass sessions the doctor opened in this browser tab (C20), by patient id. The server is the authority (it
 * checks the session on every read); this only drives the banner and its countdown so they stay visible for the whole
 * 60 minutes, across screens and page reloads. Only the patient id and the end time are kept, in sessionStorage
 * (gone when the tab closes), never patient data.
 */
const KEY = 'shp.break-glass';

type Sessions = Record<string, string>;

const listeners = new Set<() => void>();
let cache: Sessions | undefined;

function read(): Sessions {
  if (cache) return cache;
  try {
    cache = JSON.parse(sessionStorage.getItem(KEY) ?? '{}') as Sessions;
  } catch {
    cache = {};
  }
  return cache;
}

function write(next: Sessions): void {
  cache = next;
  try {
    sessionStorage.setItem(KEY, JSON.stringify(next));
  } catch {
    // storage unavailable (private mode): the banner still works until the page is reloaded
  }
  listeners.forEach((l) => l());
}

export function rememberBreakGlass(patientId: string, expiresAt: string): void {
  write({ ...read(), [patientId]: expiresAt });
}

export function forgetBreakGlass(patientId: string): void {
  write(Object.fromEntries(Object.entries(read()).filter(([id]) => id !== patientId)));
}

/** Time left as mm:ss, rounded up to whole seconds. */
export function formatRemaining(ms: number): string {
  const total = Math.max(0, Math.ceil(ms / 1000));
  const m = Math.floor(total / 60);
  const s = total % 60;
  return `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
}

/** For tests: start from no session. */
export function clearBreakGlassSessions(): void {
  write({});
}

function subscribe(listener: () => void): () => void {
  listeners.add(listener);
  return () => listeners.delete(listener);
}

/**
 * The end of the patient's active session and the milliseconds left, refreshed every second; undefined when there
 * is none or it ended (an ended session is forgotten).
 */
export function useBreakGlass(patientId: string): { expiresAt: string; remainingMs: number } | undefined {
  const sessions = useSyncExternalStore(subscribe, read);
  const expiresAt = sessions[patientId];
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    if (!expiresAt) return undefined;
    const timer = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(timer);
  }, [expiresAt]);
  const remainingMs = expiresAt ? Date.parse(expiresAt) - now : 0;
  useEffect(() => {
    if (expiresAt && remainingMs <= 0) forgetBreakGlass(patientId);
  }, [expiresAt, remainingMs, patientId]);
  return expiresAt && remainingMs > 0 ? { expiresAt, remainingMs } : undefined;
}
