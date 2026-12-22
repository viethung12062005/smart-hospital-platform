import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AuthProvider } from './AuthProvider';
import * as session from './session';
import { useAuth } from './useAuth';
import { STAFF_IDLE_MS } from './useIdleSignOut';

function Probe() {
  const auth = useAuth();
  return (
    <div>
      <span data-testid="user">{auth.user?.sub ?? 'none'}</span>
      <button onClick={() => void auth.signOut()}>out</button>
    </div>
  );
}

function setup() {
  const client = new QueryClient({ defaultOptions: { queries: { gcTime: Infinity } } });
  client.setQueryData(['patient', 'p-001'], { name: 'cached' });
  render(
    <QueryClientProvider client={client}>
      <AuthProvider>
        <Probe />
      </AuthProvider>
    </QueryClientProvider>,
  );
  return client;
}

describe('AuthProvider sign-out (NFR-SEC14)', () => {
  afterEach(() => {
    vi.restoreAllMocks();
    vi.useRealTimers();
  });

  it('manual sign-out clears the user and cached data even when signOut rejects', async () => {
    vi.spyOn(session, 'currentUser').mockResolvedValue(session.MOCK_USERS.doctor);
    const signOut = vi.spyOn(session, 'signOut').mockRejectedValue(new Error('offline'));
    const client = setup();
    expect(await screen.findByText('mock-doctor')).toBeTruthy();
    await act(async () => screen.getByText('out').click());
    expect(signOut).toHaveBeenCalledTimes(1);
    expect(screen.getByTestId('user').textContent).toBe('none');
    expect(client.getQueryData(['patient', 'p-001'])).toBeUndefined();
  });

  it('idle sign-out clears the user and cached data even when signOut rejects', async () => {
    vi.useFakeTimers();
    vi.spyOn(session, 'currentUser').mockResolvedValue(session.MOCK_USERS.doctor);
    const signOut = vi.spyOn(session, 'signOut').mockRejectedValue(new Error('offline'));
    const client = setup();
    await act(async () => {
      await Promise.resolve();
    });
    expect(screen.getByTestId('user').textContent).toBe('mock-doctor');
    await act(async () => {
      await vi.advanceTimersByTimeAsync(STAFF_IDLE_MS);
    });
    expect(signOut).toHaveBeenCalledTimes(1);
    expect(screen.getByTestId('user').textContent).toBe('none');
    expect(client.getQueryData(['patient', 'p-001'])).toBeUndefined();
  });

  it('clears the screen at once when the identity provider never answers', async () => {
    vi.spyOn(session, 'currentUser').mockResolvedValue(session.MOCK_USERS.doctor);
    const signOut = vi.spyOn(session, 'signOut').mockReturnValue(new Promise(() => undefined));
    const client = setup();
    expect(await screen.findByText('mock-doctor')).toBeTruthy();
    await act(async () => screen.getByText('out').click());
    expect(signOut).toHaveBeenCalledTimes(1);
    expect(screen.getByTestId('user').textContent).toBe('none');
    expect(client.getQueryData(['patient', 'p-001'])).toBeUndefined();
  });
});
