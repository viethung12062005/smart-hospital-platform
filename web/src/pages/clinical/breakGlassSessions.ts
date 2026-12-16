import { useQuery } from '@tanstack/react-query';
import { useEffect, useState } from 'react';
import { listBreakGlassSessions } from '@/api/clinical';
import { useAuth } from '@/auth/useAuth';

export const BREAK_GLASS_KEY = 'break-glass';

/**
 * The signed-in doctor's live break-glass sessions. The server is the only source (C31): nothing is kept in browser
 * storage, so the list is read again after a page reload. Only a doctor may call it, so it is off for everyone else.
 */
export function useBreakGlassSessions() {
  const { user } = useAuth();
  const enabled = user?.roles.includes('doctor') ?? false;
  const query = useQuery({
    queryKey: [BREAK_GLASS_KEY, user?.sub],
    queryFn: listBreakGlassSessions,
    enabled,
  });
  return {
    sessions: query.data,
    updatedAt: query.dataUpdatedAt,
    checking: enabled && query.isPending,
    error: query.error,
  };
}

/** Time left as mm:ss, rounded up to whole seconds. */
export function formatRemaining(ms: number): string {
  const total = Math.max(0, Math.ceil(ms / 1000));
  const m = Math.floor(total / 60);
  const s = total % 60;
  return `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
}

/**
 * The break-glass state of one patient: `remainingMs` (refreshed every second) while the server lists a session,
 * undefined otherwise. `checking` is true until the list is known, so a screen can hold back its write actions.
 */
export function useBreakGlass(patientId: string) {
  const { sessions, updatedAt, checking, error } = useBreakGlassSessions();
  const expiresAt = sessions?.find((s) => s.patientId === patientId)?.expiresAt;
  const [tick, setTick] = useState(() => Date.now());
  useEffect(() => {
    if (!expiresAt) return undefined;
    const timer = setInterval(() => setTick(Date.now()), 1000);
    return () => clearInterval(timer);
  }, [expiresAt]);
  // a list that has just arrived counts down from its arrival, not from when the screen mounted
  const remainingMs = expiresAt ? Math.max(0, Date.parse(expiresAt) - Math.max(tick, updatedAt)) : undefined;
  return { remainingMs, checking, error };
}
