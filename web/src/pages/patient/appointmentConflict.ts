import type { Appointment } from '@medplum/fhirtypes';
import type { QueryClient } from '@tanstack/react-query';
import { ApiError } from '@/api/client';
import { getAppointment } from '@/api/scheduling';

/**
 * After a 412 on $cancel or $reschedule: refresh the lists and read the current version (S12), so that the open dialog
 * can ask the patient to confirm again. Returns undefined when the read fails; the dialog then keeps the old version,
 * which the server rejects again.
 */
export async function reloadAfterConflict(
  queryClient: QueryClient,
  error: unknown,
  id: string,
): Promise<Appointment | undefined> {
  if (!(error instanceof ApiError) || error.status !== 412) return undefined;
  void queryClient.invalidateQueries({ queryKey: ['appointments'] });
  void queryClient.invalidateQueries({ queryKey: ['home-appointments'] });
  void queryClient.invalidateQueries({ queryKey: ['slots'] });
  try {
    return await queryClient.fetchQuery({
      queryKey: ['appointment', id],
      queryFn: () => getAppointment(id),
      staleTime: 0,
    });
  } catch {
    return undefined;
  }
}

/** True when the 412 shown by a dialog was for an older version than the appointment it now displays. */
export function isRefreshedAfterConflict(error: unknown, sent: Appointment | undefined, shown: Appointment): boolean {
  return error instanceof ApiError && error.status === 412 && sent?.meta?.versionId !== shown.meta?.versionId;
}
