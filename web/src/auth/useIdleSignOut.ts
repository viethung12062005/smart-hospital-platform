import { useEffect, useRef } from 'react';
import type { Role, SessionUser } from './roles';

/** NFR-SEC14: staff are signed out after 15 minutes of inactivity, patients after 30. */
export const STAFF_IDLE_MS = 15 * 60 * 1000;
export const PATIENT_IDLE_MS = 30 * 60 * 1000;

const ACTIVITY_EVENTS = ['pointerdown', 'pointermove', 'keydown', 'wheel', 'touchstart'] as const;

/** Idle limit for a user: staff (any non-patient role) get the stricter limit. */
export function idleLimitMs(user: SessionUser): number {
  const staff = user.roles.some((r: Role) => r !== 'patient');
  return staff ? STAFF_IDLE_MS : PATIENT_IDLE_MS;
}

/** Calls onIdle once after the role's idle limit without user activity; any activity restarts the timer. */
export function useIdleSignOut(user: SessionUser | undefined, onIdle: () => void): void {
  const onIdleRef = useRef(onIdle);
  useEffect(() => {
    onIdleRef.current = onIdle;
  });

  useEffect(() => {
    if (!user) return;
    const limit = idleLimitMs(user);
    let timer: ReturnType<typeof setTimeout>;
    const arm = () => {
      clearTimeout(timer);
      timer = setTimeout(() => onIdleRef.current(), limit);
    };
    arm();
    for (const e of ACTIVITY_EVENTS) window.addEventListener(e, arm, { passive: true });
    return () => {
      clearTimeout(timer);
      for (const e of ACTIVITY_EVENTS) window.removeEventListener(e, arm);
    };
  }, [user]);
}
