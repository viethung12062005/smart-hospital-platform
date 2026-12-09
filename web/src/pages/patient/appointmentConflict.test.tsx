import type { Appointment } from '@medplum/fhirtypes';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, renderHook } from '@testing-library/react';
import type { ReactNode } from 'react';
import { expect, it, vi } from 'vitest';
import { ApiError } from '@/api/client';
import { getAppointment } from '@/api/scheduling';
import { useConflictReload } from './appointmentConflict';

vi.mock('@/api/scheduling', () => ({ getAppointment: vi.fn() }));

it('starts a new read after a conflict and stays stale until a newer version is returned', async () => {
  const old: Appointment = {
    resourceType: 'Appointment',
    id: 'a-001',
    status: 'booked',
    participant: [],
    meta: { versionId: '1' },
  };
  const fresh: Appointment = { ...old, meta: { versionId: '2' } };
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  let finishDetail!: (appointment: Appointment) => void;
  const detail = client.fetchQuery({
    queryKey: ['appointment', old.id],
    queryFn: () =>
      new Promise<Appointment>((resolve) => {
        finishDetail = resolve;
      }),
  });
  // The conflict resets the detail query, so a read started before it is cancelled.
  const discarded = expect(detail).rejects.toThrow('CancelledError');
  vi.mocked(getAppointment).mockResolvedValueOnce(old).mockResolvedValueOnce(fresh);
  const wrapper = ({ children }: { children: ReactNode }) => (
    <QueryClientProvider client={client}>{children}</QueryClientProvider>
  );
  const { result } = renderHook(() => useConflictReload(), { wrapper });

  let reload!: Promise<void>;
  act(() => {
    reload = result.current.onError(new ApiError(412, 'conflict', 'conflict'), old);
  });
  await act(async () => {
    await Promise.resolve();
  });
  expect(getAppointment).toHaveBeenCalledTimes(1);
  await act(async () => {
    await reload;
  });
  expect(result.current.isStale(old)).toBe(true);

  await act(async () => {
    finishDetail(old);
    await discarded;
  });
  expect(client.getQueryData(['appointment', old.id])).toBeUndefined();
  expect(result.current.isStale(old)).toBe(true);
  await act(async () => {
    await result.current.reload(old);
  });
  expect(result.current.isStale(old)).toBe(false);
  expect(result.current.current(old)).toEqual(fresh);
});
