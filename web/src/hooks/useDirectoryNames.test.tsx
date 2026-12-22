import type { Patient } from '@medplum/fhirtypes';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, renderHook, waitFor } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import type { ReactNode } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { signInMock } from '@/auth/session';
import { server } from '@/mocks/server';
import { resetDirectoryLookupLimiter, usePatientNamesById } from './useDirectoryNames';

function makePatient(id: string): Patient {
  return {
    resourceType: 'Patient',
    id,
    name: [{ family: 'Nguyễn', given: [id] }],
  };
}

function makeWrapper() {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false, staleTime: 0, gcTime: Number.POSITIVE_INFINITY } },
  });
  return {
    queryClient,
    wrapper: ({ children }: { readonly children: ReactNode }) => (
      <QueryClientProvider client={queryClient}>{children}</QueryClientProvider>
    ),
  };
}

beforeEach(() => {
  signInMock('nurse');
  resetDirectoryLookupLimiter();
});

afterEach(() => {
  resetDirectoryLookupLimiter();
  vi.useRealTimers();
  vi.restoreAllMocks();
});

describe('usePatientNamesById rate limiter and abort handling', () => {
  it('stays safe on clock rollback without driving tokens negative or stalling lookups', async () => {
    let fakeNow = 100_000;
    vi.spyOn(performance, 'now').mockImplementation(() => fakeNow);

    server.use(http.get('/fhir/Patient/:id', ({ params }) => HttpResponse.json(makePatient(String(params.id)))));

    const { wrapper } = makeWrapper();
    const first = renderHook(() => usePatientNamesById(['p-before-rollback']), { wrapper });
    await waitFor(() => expect(first.result.current.get('p-before-rollback')).toBe('Nguyễn p-before-rollback'));
    first.unmount();

    // Simulate clock moving sharply backward (e.g. switching to fake timers or system clock rollback).
    fakeNow = 100;
    const second = renderHook(() => usePatientNamesById(['p-after-rollback']), { wrapper });
    await waitFor(() => expect(second.result.current.get('p-after-rollback')).toBe('Nguyễn p-after-rollback'));
    second.unmount();
  });

  it('throttles lookups past the 60-request burst and enforces the concurrency cap', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'performance'] });
    const ids = Array.from({ length: 65 }, (_, i) => `p-burst-${i + 1}`);
    const requested: string[] = [];
    let inFlight = 0;
    let maxInFlight = 0;

    server.use(
      http.get('/fhir/Patient/:id', async ({ params }) => {
        const id = String(params.id);
        requested.push(id);
        inFlight += 1;
        maxInFlight = Math.max(maxInFlight, inFlight);
        await Promise.resolve();
        inFlight -= 1;
        return HttpResponse.json(makePatient(id));
      }),
    );

    const { queryClient, wrapper } = makeWrapper();
    const { result, unmount } = renderHook(() => usePatientNamesById(ids), { wrapper });

    // Let microtasks and 0ms React Query notification batch drain the initial 60-token burst without advancing time.
    for (let i = 0; i < 40; i++) {
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0);
      });
    }

    expect(requested).toHaveLength(60);
    expect(maxInFlight).toBeLessThanOrEqual(6);
    expect(result.current.size).toBe(60);

    // Advance 1000ms (5 tokens at 5 lookups/sec) to drain the remaining 5 queued lookups.
    for (let step = 0; step < 5; step++) {
      await act(async () => {
        await vi.advanceTimersByTimeAsync(200);
      });
    }
    await act(async () => {
      await new Promise((r) => setImmediate(r));
      await vi.advanceTimersByTimeAsync(1);
    });

    expect(requested).toHaveLength(65);
    expect(queryClient.getQueryState(['patient-name', 'p-burst-65'])).toMatchObject({ status: 'success' });
    expect(ids.filter((id) => !result.current.has(id))).toEqual([]);
    expect(result.current.get('p-burst-65')).toBe('Nguyễn p-burst-65');
    unmount();
  });

  it('forwards AbortSignal through getPatient to fetch and aborts in-flight requests on unmount', async () => {
    let capturedSignal: AbortSignal | undefined;
    let releaseRequest!: () => void;
    const gate = new Promise<void>((resolve) => {
      releaseRequest = resolve;
    });

    server.use(
      http.get('/fhir/Patient/:id', async ({ params, request }) => {
        capturedSignal = request.signal;
        await gate;
        return HttpResponse.json(makePatient(String(params.id)));
      }),
    );

    const { wrapper } = makeWrapper();
    const { unmount } = renderHook(() => usePatientNamesById(['p-abort-inflight']), { wrapper });

    await waitFor(() => expect(capturedSignal).toBeDefined());
    expect(capturedSignal!.aborted).toBe(false);

    unmount();
    expect(capturedSignal!.aborted).toBe(true);
    releaseRequest();
  });

  it('releases waiting lookups and clears timers immediately on unmount', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'performance'] });
    const burstIds = Array.from({ length: 60 }, (_, i) => `p-drain-${i + 1}`);
    const queuedIds = Array.from({ length: 5 }, (_, i) => `p-queued-${i + 1}`);
    const requested: string[] = [];

    server.use(
      http.get('/fhir/Patient/:id', ({ params }) => {
        const id = String(params.id);
        requested.push(id);
        return HttpResponse.json(makePatient(id));
      }),
    );

    // First drain the 60-token burst completely.
    const first = makeWrapper();
    const burstHook = renderHook(() => usePatientNamesById(burstIds), { wrapper: first.wrapper });
    for (let i = 0; i < 40; i++) {
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0);
      });
    }
    expect(requested).toHaveLength(60);
    burstHook.unmount();

    const timersBefore = vi.getTimerCount();

    // Queue 5 more lookups while the bucket is empty: exactly one shared drain timer should be armed.
    const second = makeWrapper();
    const queuedHook = renderHook(() => usePatientNamesById(queuedIds), { wrapper: second.wrapper });
    await act(async () => {
      await vi.advanceTimersByTimeAsync(0);
    });
    expect(requested).toHaveLength(60);
    expect(vi.getTimerCount()).toBe(timersBefore + 1);

    // Unmount releases all waiting lookups and clears the drain timer immediately.
    queuedHook.unmount();
    expect(vi.getTimerCount()).toBe(timersBefore);

    await act(async () => {
      await vi.advanceTimersByTimeAsync(5000);
    });
    expect(requested).toHaveLength(60);
  });

  it('applies shared Retry-After cooldown on 429, bounds retries, and never retries 403/404', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'performance'] });
    const counts = new Map<string, number>();

    server.use(
      http.get('/fhir/Patient/:id', ({ params }) => {
        const id = String(params.id);
        const n = (counts.get(id) ?? 0) + 1;
        counts.set(id, n);
        if (id === 'p-429-once' && n === 1) {
          return HttpResponse.json(
            { code: 'rate-limit-exceeded', detail: 'Too many requests' },
            { status: 429, headers: { 'Retry-After': '1' } },
          );
        }
        if (id === 'p-429-always') {
          return HttpResponse.json(
            { code: 'rate-limit-exceeded', detail: 'Too many requests' },
            { status: 429, headers: { 'Retry-After': '1' } },
          );
        }
        if (id === 'p-403') return HttpResponse.json({ code: 'forbidden' }, { status: 403 });
        if (id === 'p-404') return HttpResponse.json({ code: 'not-found' }, { status: 404 });
        return HttpResponse.json(makePatient(id));
      }),
    );

    // 8 IDs: concurrency cap is 6, so p-after-cooldown-1 and p-after-cooldown-2 sit in the queue when 429 hits.
    const ids = [
      'p-429-once',
      'p-429-always',
      'p-403',
      'p-404',
      'p-ok-1',
      'p-ok-2',
      'p-after-cooldown-1',
      'p-after-cooldown-2',
    ];
    const { wrapper } = makeWrapper();
    const { result, unmount } = renderHook(() => usePatientNamesById(ids), { wrapper });

    for (let i = 0; i < 15; i++) {
      await act(async () => {
        await Promise.resolve();
      });
    }

    // First 6 ran; queued lookups and 429 retries must be paused during the 1s cooldown.
    expect(counts.get('p-429-once')).toBe(1);
    expect(counts.get('p-429-always')).toBe(1);
    expect(counts.get('p-403')).toBe(1);
    expect(counts.get('p-404')).toBe(1);
    expect(counts.get('p-after-cooldown-1') ?? 0).toBe(0);
    expect(counts.get('p-after-cooldown-2') ?? 0).toBe(0);

    // Mid-cooldown (500ms): still paused.
    await act(async () => {
      await vi.advanceTimersByTimeAsync(500);
    });
    expect(counts.get('p-after-cooldown-1') ?? 0).toBe(0);
    expect(counts.get('p-429-once')).toBe(1);

    // After cooldown + token refills: queued lookups and bounded 429 retry complete; persistent 429 stops at 2 tries.
    for (let step = 0; step < 20; step++) {
      await act(async () => {
        await vi.advanceTimersByTimeAsync(200);
      });
    }

    expect(counts.get('p-429-once')).toBe(2);
    expect(counts.get('p-429-always')).toBe(2);
    expect(counts.get('p-403')).toBe(1);
    expect(counts.get('p-404')).toBe(1);
    expect(result.current.get('p-429-once')).toBe('Nguyễn p-429-once');
    expect(result.current.get('p-after-cooldown-1')).toBe('Nguyễn p-after-cooldown-1');
    expect(result.current.get('p-after-cooldown-2')).toBe('Nguyễn p-after-cooldown-2');
    unmount();
  });
});
