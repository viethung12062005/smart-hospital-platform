import { useEffect, useState, useSyncExternalStore } from 'react';

/**
 * Break-glass sessions the doctor opened in this app (C20), by patient id. The server is the authority (it checks the
 * session on every read); this drives the banner, the read-only state and the removal of cached data at expiry.
 *
 * 09 has no endpoint to read a session back, so to survive a page reload the patient id and end time (never the reason
 * or any clinical data) are kept in sessionStorage, tied to the signed-in user and removed at expiry and sign-out.
 */
type Sessions = Readonly<Record<string, string>>;

const STORAGE_KEY = 'shp.breakGlass';
const listeners = new Set<() => void>();
const endListeners = new Set<() => void>();
let sessions: Sessions = {};
let owner: string | undefined;
let timer: ReturnType<typeof setInterval> | undefined;

const isLive = (expiresAt: unknown): expiresAt is string =>
  typeof expiresAt === 'string' && Date.parse(expiresAt) > Date.now();

/** Best-effort: blocked or full storage only loses the restore after a reload, never the session or sign-out. */
function persist(): void {
  try {
    if (owner && Object.keys(sessions).length > 0) {
      sessionStorage.setItem(STORAGE_KEY, JSON.stringify({ sub: owner, sessions }));
    } else {
      sessionStorage.removeItem(STORAGE_KEY);
    }
  } catch {
    // the sessions in memory stay authoritative for this page
  }
}

function stored(sub: string): Sessions {
  try {
    const saved = JSON.parse(sessionStorage.getItem(STORAGE_KEY) ?? 'null') as {
      sub?: string;
      sessions?: Sessions;
    } | null;
    if (saved?.sub !== sub) return {};
    return Object.fromEntries(Object.entries(saved.sessions ?? {}).filter(([, expiresAt]) => isLive(expiresAt)));
  } catch {
    return {};
  }
}

/** Expiry is watched here, not by a screen: a session also ends while no screen of the patient is open. */
function watch(): void {
  const needed = Object.keys(sessions).length > 0;
  if (needed && timer === undefined) timer = setInterval(sweep, 1000);
  if (!needed && timer !== undefined) {
    clearInterval(timer);
    timer = undefined;
  }
}

function update(next: Sessions): void {
  sessions = next;
  watch();
  listeners.forEach((l) => l());
}

function write(next: Sessions): void {
  update(next);
  persist();
}

function sweep(): void {
  const live = Object.entries(sessions).filter(([, expiresAt]) => isLive(expiresAt));
  if (live.length === Object.keys(sessions).length) return;
  // drop the cached data first, so no render sees "no session" together with data read inside it
  endListeners.forEach((l) => l());
  write(Object.fromEntries(live));
}

/** Called when a session expires. */
export function onBreakGlassExpired(listener: () => void): () => void {
  endListeners.add(listener);
  return () => endListeners.delete(listener);
}

/** Take over the stored sessions of the signed-in user (after a reload); another user's sessions are discarded. */
export function restoreBreakGlass(sub: string): void {
  if (owner === sub) return;
  const restored = stored(sub);
  owner = sub;
  write(restored);
}

export function rememberBreakGlass(patientId: string, expiresAt: string): void {
  write({ ...sessions, [patientId]: expiresAt });
}

/** Sign-out (and tests): no session stays in memory or in storage. */
export function clearBreakGlassSessions(): void {
  owner = undefined;
  write({});
}

/** For tests: lose what a page reload loses (memory), keeping sessionStorage. */
export function dropBreakGlassMemory(): void {
  owner = undefined;
  update({});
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
 * is none or it expired.
 */
export function useBreakGlass(patientId: string): { expiresAt: string; remainingMs: number } | undefined {
  const current = useSyncExternalStore(subscribe, snapshot);
  const expiresAt = current[patientId];
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    if (!expiresAt) return undefined;
    const tick = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(tick);
  }, [expiresAt]);
  return expiresAt ? { expiresAt, remainingMs: Math.max(0, Date.parse(expiresAt) - now) } : undefined;
}
