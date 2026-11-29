import { useEffect, useState, useSyncExternalStore } from 'react';

/**
 * Break-glass sessions the doctor opened in this app (C20), by patient id. The server is the authority (it checks the
 * session on every read); this only drives the banner and its countdown so they stay visible for the whole 60 minutes
 * while the doctor moves between screens. Kept in memory only: nothing about the patient goes into browser storage
 * (web/README rule 7), so a full page reload loses the banner (the server still applies the session).
 */
type Sessions = Readonly<Record<string, string>>;

const listeners = new Set<() => void>();
let sessions: Sessions = {};

function write(next: Sessions): void {
  sessions = next;
  listeners.forEach((l) => l());
}

export function rememberBreakGlass(patientId: string, expiresAt: string): void {
  write({ ...sessions, [patientId]: expiresAt });
}

export function forgetBreakGlass(patientId: string): void {
  write(Object.fromEntries(Object.entries(sessions).filter(([id]) => id !== patientId)));
}

/** For tests: start from no session. */
export function clearBreakGlassSessions(): void {
  write({});
}

function subscribe(listener: () => void): () => void {
  listeners.add(listener);
  return () => listeners.delete(listener);
}

const snapshot = () => sessions;

/** Time left as mm:ss, rounded up to whole seconds. */
export function formatRemaining(ms: number): string {
  const total = Math.max(0, Math.ceil(ms / 1000));
  const m = Math.floor(total / 60);
  const s = total % 60;
  return `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
}

/**
 * The end of the patient's active session and the milliseconds left, refreshed every second; undefined when there
 * is none or it ended (an ended session is forgotten).
 */
export function useBreakGlass(patientId: string): { expiresAt: string; remainingMs: number } | undefined {
  const current = useSyncExternalStore(subscribe, snapshot);
  const expiresAt = current[patientId];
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
