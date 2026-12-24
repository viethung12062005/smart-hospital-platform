import { useQueryClient } from '@tanstack/react-query';
import { useCallback, useEffect, useMemo, useState, type ReactNode } from 'react';
import { getConfig } from '@/config';
import { AuthContext, type AuthState } from './context';
import type { SessionUser } from './roles';
import * as session from './session';
import { useIdleSignOut } from './useIdleSignOut';

export function AuthProvider({ children }: { readonly children: ReactNode }) {
  const [user, setUser] = useState<SessionUser | undefined>();
  const [loading, setLoading] = useState(true);
  const mode = getConfig().authMode;

  const refresh = useCallback(async () => {
    setUser(await session.currentUser());
    setLoading(false);
  }, []);

  useEffect(() => {
    let active = true;
    void session.currentUser().then((u) => {
      if (!active) return;
      setUser(u);
      setLoading(false);
    });
    return () => {
      active = false;
    };
  }, []);

  const queryClient = useQueryClient();
  /** Clears the screen and cached patient data first: a hanging identity provider must not keep them visible. */
  const endSession = useCallback(async () => {
    queryClient.clear();
    setUser(undefined);
    await session.signOut().catch(() => undefined);
  }, [queryClient]);

  useIdleSignOut(user, () => void endSession());

  const value = useMemo<AuthState>(
    () => ({
      user,
      loading,
      mode,
      refresh,
      signIn: (returnTo) => session.signIn(returnTo),
      signUp: (returnTo) => session.signUp(returnTo),
      signInAs: (role) => setUser(session.signInMock(role)),
      signInNewPatientMock: () => setUser(session.signInMockNewPatient()),
      signOut: endSession,
    }),
    [user, loading, mode, refresh, endSession],
  );

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}
