import { UserManager } from 'oidc-client-ts';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { getConfig, setConfigForTest } from '@/config';
import { signOut } from './session';

describe('session.signOut (NFR-SEC14)', () => {
  let saved: ReturnType<typeof getConfig>;
  beforeEach(() => {
    saved = getConfig();
    setConfigForTest({ ...saved, authMode: 'oidc' });
  });
  afterEach(() => {
    setConfigForTest(saved);
    vi.restoreAllMocks();
  });

  it('removes the local OIDC session and resolves when the identity provider cannot be reached', async () => {
    vi.spyOn(UserManager.prototype, 'signoutRedirect').mockRejectedValue(new Error('offline'));
    const removeUser = vi.spyOn(UserManager.prototype, 'removeUser').mockResolvedValue(undefined);
    await expect(signOut()).resolves.toBeUndefined();
    expect(removeUser).toHaveBeenCalledTimes(1);
  });

  it('still resolves when removing the local session also fails', async () => {
    vi.spyOn(UserManager.prototype, 'signoutRedirect').mockRejectedValue(new Error('offline'));
    vi.spyOn(UserManager.prototype, 'removeUser').mockRejectedValue(new Error('storage'));
    await expect(signOut()).resolves.toBeUndefined();
  });
});
