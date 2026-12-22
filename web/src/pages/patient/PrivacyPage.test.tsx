import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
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
