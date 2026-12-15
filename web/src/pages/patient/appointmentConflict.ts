import type { Appointment } from '@medplum/fhirtypes';
import { useQueryClient } from '@tanstack/react-query';
import { useRef, useState } from 'react';
import { ApiError } from '@/api/client';
import { getAppointment } from '@/api/scheduling';

export type ConflictReload = {
  /** The S12 result kept for this appointment when it is newer than the given copy, otherwise the given copy. */
  readonly current: (appointment: Appointment) => Appointment;
  readonly reload: (target: Appointment) => Promise<void>;
  /** True while the S12 re-read for this appointment is in flight. */
  readonly isReloading: (shown: Appointment) => boolean;
  /** True from a 412 until S12 returns a newer version, whatever dialog is open. */
  readonly isStale: (shown: Appointment) => boolean;
  readonly onError: (error: unknown, sent: Appointment) => Promise<void>;
};

const keyOf = (appointment: Appointment): string => appointment.id ?? '';

const versionOf = (appointment: Appointment): number => Number(appointment.meta?.versionId ?? 0);

function without<T>(map: Readonly<Record<string, T>>, key: string): Record<string, T> {
  const copy = { ...map };
  delete copy[key];
  return copy;
}

/**
 * After a 412 on $cancel or $reschedule: refresh the lists and read the current version (S12). The appointment stays
 * stale, and must not be confirmed by either action, until that read returns a newer version; `reload` repeats it. The result is kept
 * per appointment id, because the dialog may be closed by then and the list may still hold the rejected version.
 *
 * Call it once at page scope and share it between the actions: closing a dialog or switching action must not discard it.
 */
export function useConflictReload(): ConflictReload {
  const queryClient = useQueryClient();
  const [stale, setStale] = useState<Readonly<Record<string, true>>>({});
  const [reloading, setReloading] = useState<Readonly<Record<string, true>>>({});
  const [reread, setReread] = useState<Readonly<Record<string, Appointment>>>({});
  const rejected = useRef<Record<string, number>>({});

  async function reload(target: Appointment): Promise<void> {
    const key = keyOf(target);
    setStale((m) => ({ ...m, [key]: true }));
    setReloading((m) => ({ ...m, [key]: true }));
    void queryClient.invalidateQueries({ queryKey: ['appointments'] });
    void queryClient.invalidateQueries({ queryKey: ['home-appointments'] });
    void queryClient.invalidateQueries({ queryKey: ['queue'] });
    void queryClient.invalidateQueries({ queryKey: ['slots'] });
    // Reset, not invalidate: the cached detail is known to be old, so it must not be shown while or if a re-read fails.
    void queryClient.resetQueries({ queryKey: ['appointment', target.id], exact: true });
    try {
      const fresh = await getAppointment(target.id!);
      if (versionOf(fresh) > (rejected.current[key] ?? versionOf(target))) {
        setReread((m) => ({ ...m, [key]: fresh }));
        delete rejected.current[key];
        setStale((m) => without(m, key));
      }
    } catch {
      // This appointment stays stale; the dialog offers to read it again.
    } finally {
      setReloading((m) => without(m, key));
    }
  }

  return {
    current: (appointment) => {
      const kept = reread[keyOf(appointment)];
      return kept && versionOf(kept) > versionOf(appointment) ? kept : appointment;
    },
    reload,
    isReloading: (shown) => keyOf(shown) in reloading,
    isStale: (shown) => keyOf(shown) in stale,
    onError: async (error, sent) => {
      if (error instanceof ApiError && error.status === 412) {
        rejected.current[keyOf(sent)] = versionOf(sent);
        await reload(sent);
      }
    },
  };
}

/** True when the 412 shown by a dialog was for an older version than the appointment it now displays. */
export function isRefreshedAfterConflict(error: unknown, sent: Appointment | undefined, shown: Appointment): boolean {
  return error instanceof ApiError && error.status === 412 && sent?.meta?.versionId !== shown.meta?.versionId;
}
