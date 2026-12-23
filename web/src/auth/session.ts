import { UserManager, WebStorageStateStore, type User } from 'oidc-client-ts';
import { getConfig } from '@/config';
import { decodeJwtPayload, rolesFromClaims, type Role, type SessionUser } from './roles';

/**
 * The single token source for the API-calling layer. Two modes:
 * - oidc: Authorization Code + PKCE with the shp-web client (Keycloak realm, identical in every environment);
 * - mock: a mock user picked on the login screen, with a fake token (MSW does not verify signatures).
 */
let manager: UserManager | undefined;
let mockUser: (SessionUser & { token: string }) | undefined;

function oidc(): UserManager {
  if (!manager) {
    const cfg = getConfig();
    manager = new UserManager({
      authority: cfg.authority,
      client_id: cfg.clientId,
      redirect_uri: `${window.location.origin}/auth/callback`,
      post_logout_redirect_uri: window.location.origin,
      response_type: 'code',
      scope: cfg.scope,
      // sessionStorage: the token is lost when the tab closes, reducing risk on shared hospital machines.
      userStore: new WebStorageStateStore({ store: window.sessionStorage }),
      automaticSilentRenew: true,
    });
  }
  return manager;
}

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export function isUuid(value: string | undefined | null): boolean {
  return Boolean(value && UUID_RE.test(value.trim()));
}

export function toSessionUser(user: User): SessionUser {
  const claims = decodeJwtPayload(user.access_token);
  const profile = user.profile;
  const rawName = profile.name?.trim();
  const fullName = rawName && !isUuid(rawName) ? rawName : undefined;
  const givenFamily = [profile.given_name, profile.family_name].filter(Boolean).join(' ').trim();
  const safeGivenFamily = givenFamily && !isUuid(givenFamily) ? givenFamily : undefined;
  const rawUsername =
    (typeof profile.preferred_username === 'string' ? profile.preferred_username.trim() : '') ||
    (typeof claims['preferred_username'] === 'string' ? String(claims['preferred_username']).trim() : '');
  const safeUsername = rawUsername && !isUuid(rawUsername) ? rawUsername : undefined;
  const rawEmail =
    (typeof profile.email === 'string' ? profile.email.trim() : '') ||
    (typeof claims['email'] === 'string' ? String(claims['email']).trim() : '');
  const emailPrefix = rawEmail.includes('@') ? rawEmail.split('@')[0]?.trim() : undefined;
  const safeEmailPrefix = emailPrefix && !isUuid(emailPrefix) ? emailPrefix : undefined;
  const name = fullName ?? safeGivenFamily ?? safeUsername ?? safeEmailPrefix ?? 'Tài khoản mới';
  const fhirUser = (claims['fhir_user'] ?? claims['fhirUser'] ?? profile['fhir_user']) as string | undefined;
  return { sub: profile.sub, name, roles: rolesFromClaims(claims), fhirUser };
}

export async function currentUser(): Promise<SessionUser | undefined> {
  if (getConfig().authMode === 'mock') return mockUser;
  const user = await oidc().getUser();
  return user && !user.expired ? toSessionUser(user) : undefined;
}

export async function accessToken(): Promise<string | undefined> {
  if (getConfig().authMode === 'mock') return mockUser?.token;
  const user = await oidc().getUser();
  if (!user) return undefined;
  // An expired token (tab asleep, failed background renewal) is renewed before the request goes out.
  return user.expired ? renewAccessToken() : user.access_token;
}

/**
 * Get a fresh access token without user interaction (refresh token / silent renew). Returns undefined when that is not
 * possible any more (the Keycloak session itself has ended), so the caller can send the user to sign in.
 */
export async function renewAccessToken(): Promise<string | undefined> {
  if (getConfig().authMode === 'mock') return mockUser?.token;
  try {
    const user = await oidc().signinSilent();
    return user && !user.expired ? user.access_token : undefined;
  } catch {
    return undefined;
  }
}

/** The session cannot be renewed: sign in again and come back to the current page (no-op in mock mode). */
export async function onSessionExpired(): Promise<void> {
  if (getConfig().authMode === 'mock') return;
  await signIn(`${window.location.pathname}${window.location.search}`);
}

export async function signIn(returnTo = '/'): Promise<void> {
  await oidc().signinRedirect({ state: { returnTo } });
}

/** OIDC Initiating User Registration (`prompt=create`): opens Keycloak's patient sign-up flow directly. */
export async function signUp(returnTo = '/profile'): Promise<void> {
  await oidc().signinRedirect({ state: { returnTo }, extraQueryParams: { prompt: 'create' } });
}

export async function completeSignIn(): Promise<string> {
  const user = await oidc().signinRedirectCallback();
  const state = user.state as { returnTo?: string } | undefined;
  return state?.returnTo ?? '/';
}

export async function signOut(): Promise<void> {
  if (getConfig().authMode === 'mock') {
    mockUser = undefined;
    return;
  }
  const m = oidc();
  try {
    await m.signoutRedirect();
  } catch {
    // Identity provider unreachable (offline, IdP down): still drop the local session so a reload does not restore it.
    await m.removeUser().catch(() => undefined);
  }
}

/** Mock users for mock mode and tests (synthetic data per docs/00-synthetic-data.md). */
export const MOCK_USERS: Record<Role, SessionUser> = {
  patient: { sub: 'mock-patient', name: 'Nguyễn Thị Lan', roles: ['patient'], fhirUser: 'Patient/p-001' },
  doctor: { sub: 'mock-doctor', name: 'BS. Lê Minh Quân', roles: ['doctor'], fhirUser: 'Practitioner/pr-001' },
  nurse: { sub: 'mock-nurse', name: 'ĐD. Trần Thu Hà', roles: ['nurse'], fhirUser: 'Practitioner/pr-101' },
  admin: { sub: 'mock-admin', name: 'Phạm Quang Huy', roles: ['admin'], fhirUser: 'Practitioner/pr-201' },
  dpo: { sub: 'mock-dpo', name: 'Vũ Hải Yến', roles: ['dpo'], fhirUser: 'Practitioner/pr-301' },
};

export function signInMock(role: Role): SessionUser {
  const user = MOCK_USERS[role];
  mockUser = { ...user, token: `mock.${btoa(JSON.stringify({ sub: user.sub, roles: user.roles }))}.sig` };
  return user;
}

/** Mock mode: sign in as a brand-new patient account without a linked FHIR Patient record yet. */
export function signInMockNewPatient(): SessionUser {
  const sub = `mock-new-patient-${Date.now()}`;
  const user: SessionUser = { sub, name: 'Bệnh nhân mới', roles: ['patient'] };
  mockUser = { ...user, token: `mock.${btoa(JSON.stringify({ sub: user.sub, roles: user.roles }))}.sig` };
  return user;
}
