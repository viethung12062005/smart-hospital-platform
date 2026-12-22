import { useEffect, useRef } from 'react';
import type { Role, SessionUser } from './roles';

/** NFR-SEC14: staff are signed out after 15 minutes of inactivity, patients after 30. */
export const STAFF_IDLE_MS = 15 * 60 * 1000;
export const PATIENT_IDLE_MS = 30 * 60 * 1000;

const ACTIVITY_EVENTS = ['pointerdown', 'pointermove', 'keydown', 'wheel', 'touchstart'] as const;

/** Idle limit for a user: only a user whose roles are exactly `patient` gets 30 minutes; anything else fails closed to staff. */
export function idleLimitMs(user: SessionUser): number {
  const patientOnly = user.roles.length > 0 && user.roles.every((r: Role) => r === 'patient');
  return patientOnly ? PATIENT_IDLE_MS : STAFF_IDLE_MS;
}

/**
 * Calls onIdle once after the role's idle limit without user activity. Elapsed time is measured on the wall clock, so a
 * suspended timer (laptop sleep, throttled tab) is caught on visibilitychange/focus, and activity after the limit signs
 * out instead of extending the session.
 */
export function useIdleSignOut(user: SessionUser | undefined, onIdle: () => void): void {
  const onIdleRef = useRef(onIdle);
  useEffect(() => {
    onIdleRef.current = onIdle;
  });

  useEffect(() => {
    if (!user) return;
    const limit = idleLimitMs(user);
    let last = Date.now();
    let timer: ReturnType<typeof setTimeout> | undefined;
    const elapsed = () => Date.now() - last;
    const detach = () => {
      clearTimeout(timer);
      for (const e of ACTIVITY_EVENTS) window.removeEventListener(e, onActivity);
      window.removeEventListener('focus', check);
      document.removeEventListener('visibilitychange', check);
    };
    function fire() {
      detach(); // once only: nothing can re-arm while sign-out is pending
      onIdleRef.current();
    }
    function schedule() {
      clearTimeout(timer);
      timer = setTimeout(check, limit - elapsed());
    }
    function check() {
      if (elapsed() >= limit) fire();
      else schedule();
    }
    function onActivity() {
      if (elapsed() >= limit) return fire();
      last = Date.now();
      schedule();
    }
    schedule();
    for (const e of ACTIVITY_EVENTS) window.addEventListener(e, onActivity, { passive: true });
    window.addEventListener('focus', check);
    document.addEventListener('visibilitychange', check);
    return detach;
  }, [user]);
}
