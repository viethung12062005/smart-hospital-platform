import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { MOCK_USERS } from '@/auth/session';
import i18n from '@/i18n';
import { resetMockDb } from '@/mocks/handlers';
import { server } from '@/mocks/server';
import { renderApp } from '@/test/render';

interface StoredConsent {
  consentId: string;
  patientId: string;
  purpose: 'ai-processing';
  version: number;
  status: 'granted' | 'withdrawn';
  termsVersion: string;
  actorFhirUser: string;
  onBehalfOf: string | null;
  relationship: null;
  recordedAt: string;
}

function setupConsentApi() {
  const history: StoredConsent[] = [];
  const receivedIfMatch: string[] = [];

  server.use(
    http.get('*/api/v1/clinical/patients/:id/consents', ({ params }) => {
      const latest = history[0] ?? null;
      const version = latest?.version ?? 0;
      return HttpResponse.json(
        {
          patientId: String(params.id),
          current: { 'ai-processing': latest },
          history,
        },
        { headers: { ETag: `W/"${version}"` } },
      );
    }),
    http.post('*/api/v1/clinical/patients/:id/consents', async ({ params, request }) => {
      const ifMatch = request.headers.get('if-match') ?? '';
      receivedIfMatch.push(ifMatch);
      const currentVersion = history[0]?.version ?? 0;
      if (ifMatch !== `W/"${currentVersion}"`) {
        return HttpResponse.json(
          { type: 'about:blank', title: 'Conflict', status: 412, code: 'version-conflict' },
          { status: 412 },
        );
      }
      const body = (await request.json()) as {
        purpose: 'ai-processing';
        status: 'granted' | 'withdrawn';
        termsVersion: string;
      };
      const next: StoredConsent = {
        consentId: `c-${currentVersion + 1}`,
        patientId: String(params.id),
        purpose: body.purpose,
        version: currentVersion + 1,
        status: body.status,
        termsVersion: body.termsVersion,
        actorFhirUser: `Patient/${String(params.id)}`,
        onBehalfOf: null,
        relationship: null,
        recordedAt: '2026-12-22T09:00:00Z',
      };
      history.unshift(next);
      return HttpResponse.json(next, { status: 201, headers: { ETag: `W/"${next.version}"` } });
    }),
  );

  return { history, receivedIfMatch };
}

beforeEach(async () => {
  resetMockDb();
  await i18n.changeLanguage('vi');
});

afterEach(async () => {
  await i18n.changeLanguage('vi');
});

describe('PrivacyPage (manage-consent)', () => {
  it('works for a token without a fhirUser claim: the patient id comes from GET /me', async () => {
    const asked: string[] = [];
    setupConsentApi();
    server.events.on('request:start', ({ request }) => {
      if (request.url.endsWith('/consents')) asked.push(new URL(request.url).pathname);
    });
    // Real Keycloak tokens carry no fhirUser: remove it from the session, and let only /me know the patient.
    const claimed = MOCK_USERS.patient;
    MOCK_USERS.patient = { sub: claimed.sub, name: claimed.name, roles: claimed.roles };
    server.use(
      http.get('*/api/v1/me', () =>
        HttpResponse.json({
          sub: 'mock-patient',
          roles: ['patient'],
          fhirUser: 'Patient/p-from-me',
          linkedProfiles: [],
        }),
      ),
    );
    try {
      renderApp('/privacy', 'patient');
      expect(await screen.findByRole('switch', { name: 'Cho phép xử lý dữ liệu sức khỏe bằng AI' })).not.toBeChecked();
      expect(asked).toEqual(['/api/v1/clinical/patients/p-from-me/consents']);
    } finally {
      MOCK_USERS.patient = claimed;
      server.events.removeAllListeners();
    }
  });

  it('lets a guardian grant for a child, and does not offer a proxy profile', async () => {
    const user = userEvent.setup();
    const { history } = setupConsentApi();
    const link = { scope: 'full', expiresAt: null };
    server.use(
      http.get('*/api/v1/me', () =>
        HttpResponse.json({
          sub: 'mock-patient',
          roles: ['patient'],
          fhirUser: 'Patient/p-001',
          linkedProfiles: [
            { ...link, patientId: 'child-1', relationship: 'guardian' },
            { ...link, patientId: 'adult-1', relationship: 'proxy' },
          ],
        }),
      ),
      http.get('*/api/v1/me/profiles', () =>
        HttpResponse.json([
          { ...link, profileId: 'l1', patientId: 'child-1', displayName: 'Bé An', relationship: 'guardian' },
          { ...link, profileId: 'l2', patientId: 'adult-1', displayName: 'Bà Hoa', relationship: 'proxy' },
        ]),
      ),
    );
    renderApp('/privacy', 'patient');

    await user.click(await screen.findByRole('button', { name: 'Bé An' }));
    expect(screen.queryByRole('button', { name: 'Bà Hoa' })).not.toBeInTheDocument();
    await user.click(await screen.findByRole('switch', { name: 'Cho phép xử lý dữ liệu sức khỏe bằng AI' }));
    await waitFor(() => expect(history.map((c) => c.patientId)).toEqual(['child-1']));
  });

  it('shows an error with retry, and no consent state, when the consent cannot be read', async () => {
    const user = userEvent.setup();
    setupConsentApi();
    server.use(
      http.get(
        '*/api/v1/clinical/patients/:id/consents',
        () => HttpResponse.json({ title: 'Error', status: 500, code: 'internal-error' }, { status: 500 }),
        { once: true },
      ),
    );
    renderApp('/privacy', 'patient');

    const retry = await screen.findByRole('button', { name: 'Thử lại' });
    expect(screen.queryByRole('switch')).not.toBeInTheDocument();
    expect(screen.queryByText('Chưa cho phép (mặc định)')).not.toBeInTheDocument();

    await user.click(retry);
    expect(await screen.findByRole('switch')).not.toBeChecked();
    expect(screen.queryByRole('button', { name: 'Thử lại' })).not.toBeInTheDocument();
  });

  it('views default not-granted state, grants consent, then withdraws with confirmation and keeps history', async () => {
    const user = userEvent.setup();
    const { receivedIfMatch } = setupConsentApi();

    const { container } = renderApp('/privacy', 'patient');

    // Default state: unchecked switch, not granted badge, empty history
    const toggle = await screen.findByRole('switch', { name: 'Cho phép xử lý dữ liệu sức khỏe bằng AI' });
    expect(toggle).not.toBeChecked();
    expect(screen.getByText('Chưa cho phép (mặc định)')).toBeInTheDocument();
    expect(screen.getByText(/không ảnh hưởng đến đặt lịch khám/i)).toBeInTheDocument();

    // Accessibility check on initial render: heading, labeled switch, no unlabeled controls
    expect(screen.getByRole('heading', { level: 1, name: 'Quyền riêng tư' })).toBeInTheDocument();
    expect(container.querySelectorAll('input[type="checkbox"]:not([aria-label])')).toHaveLength(0);

    // Grant consent -> sends If-Match: W/"0"
    await user.click(toggle);
    await waitFor(() => expect(toggle).toBeChecked());
    expect(receivedIfMatch).toEqual(['W/"0"']);
    expect(screen.getByText('Đang cho phép')).toBeInTheDocument();

    const table = await screen.findByRole('table', { name: 'Lịch sử đồng ý' });
    expect(within(table).getByText('v1')).toBeInTheDocument();
    expect(within(table).getByText('Đã đồng ý')).toBeInTheDocument();

    // Withdraw consent -> opens confirmation modal first
    await user.click(toggle);
    const dialog = await screen.findByRole('dialog', {
      name: 'Xác nhận rút lại sự đồng ý xử lý dữ liệu bằng AI',
    });
    expect(within(dialog).getByText(/Đặt lịch và khám bệnh vẫn hoạt động bình thường/)).toBeInTheDocument();

    await user.click(within(dialog).getByRole('button', { name: 'Xác nhận rút lại' }));
    await waitFor(() => expect(toggle).not.toBeChecked());
    expect(receivedIfMatch).toEqual(['W/"0"', 'W/"1"']);
    expect(screen.getByText('Đã rút lại sự đồng ý')).toBeInTheDocument();

    // Both immutable versions remain in history table
    const updatedTable = screen.getByRole('table', { name: 'Lịch sử đồng ý' });
    expect(within(updatedTable).getByText('v2')).toBeInTheDocument();
    expect(within(updatedTable).getByText('v1')).toBeInTheDocument();
    expect(within(updatedTable).getByText('Đã rút lại')).toBeInTheDocument();
  });

  it('renders clearly in English with accessible controls', async () => {
    await i18n.changeLanguage('en');
    setupConsentApi();

    renderApp('/privacy', 'patient');

    expect(await screen.findByRole('heading', { level: 1, name: 'Privacy' })).toBeInTheDocument();
    const toggle = await screen.findByRole('switch', { name: 'Allow processing health data with AI' });
    expect(toggle).not.toBeChecked();
    expect(screen.getByText('Not granted (default)')).toBeInTheDocument();
    expect(screen.getByText(/does not affect booking appointments/i)).toBeInTheDocument();
  });
});
