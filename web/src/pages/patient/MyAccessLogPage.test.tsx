import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { MOCK_USERS } from '@/auth/session';
import i18n from '@/i18n';
import { resetMockDb } from '@/mocks/handlers';
import { server } from '@/mocks/server';
import { renderApp } from '@/test/render';

beforeEach(async () => {
  resetMockDb();
  await i18n.changeLanguage('vi');
});

afterEach(async () => {
  await i18n.changeLanguage('vi');
});

describe('MyAccessLogPage (view-my-access-log, AC-AL.1)', () => {
  it('displays doctor access, highlights emergency access with DPO review status, and supports paging', async () => {
    const user = userEvent.setup();
    const cursors: Array<string | null> = [];

    server.use(
      http.get('*/api/v1/audit/my-access-log', ({ request }) => {
        const qs = new URL(request.url).searchParams;
        const cursor = qs.get('cursor');
        cursors.push(cursor);

        if (!cursor) {
          return HttpResponse.json({
            items: [
              {
                occurredAt: '2026-12-22T02:02:00Z',
                actorRole: 'doctor',
                actorName: 'BS. Nguyễn Minh Anh',
                department: 'Tim mạch',
                action: 'read',
                purposeOfUse: 'TREAT',
                emergencyAccess: false,
                dpoReviewStatus: null,
              },
              {
                occurredAt: '2026-12-20T08:15:00Z',
                actorRole: 'doctor',
                actorName: 'BS. Trần Quốc Bảo',
                department: 'Cấp cứu',
                action: 'break-glass-start',
                purposeOfUse: 'ETREAT',
                emergencyAccess: true,
                dpoReviewStatus: 'pending',
              },
            ],
            nextCursor: 'cursor-page-2',
          });
        }

        return HttpResponse.json({
          items: [
            {
              occurredAt: '2026-12-18T03:00:00Z',
              actorRole: 'nurse',
              actorName: 'ĐD. Lê Thị Hoa',
              department: 'Nội tổng quát',
              action: 'download-url',
              purposeOfUse: 'ETREAT',
              emergencyAccess: true,
              dpoReviewStatus: 'reviewed',
            },
          ],
          nextCursor: null,
        });
      }),
    );

    renderApp('/my-access-log', 'patient');

    // Heading and accessible table check
    expect(await screen.findByRole('heading', { level: 1, name: 'Lịch sử truy cập hồ sơ' })).toBeInTheDocument();
    const table = await screen.findByRole('table', { name: 'Danh sách lượt truy cập hồ sơ' });

    expect(within(table).getByText('BS. Nguyễn Minh Anh')).toBeInTheDocument();
    expect(within(table).getByText('Tim mạch')).toBeInTheDocument();
    expect(within(table).getByText('Xem hồ sơ')).toBeInTheDocument();
    expect(within(table).getByText('Điều trị')).toBeInTheDocument();

    // Emergency access row is highlighted with DPO pending badge
    expect(within(table).getByText('BS. Trần Quốc Bảo')).toBeInTheDocument();
    expect(within(table).getByText('Chờ DPO xem xét')).toBeInTheDocument();

    // Load page 2 via cursor
    const loadMoreBtn = screen.getByRole('button', { name: 'Tải thêm' });
    await user.click(loadMoreBtn);

    expect(await within(table).findByText('ĐD. Lê Thị Hoa')).toBeInTheDocument();
    expect(within(table).getByText('DPO đã xem xét')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Tải thêm' })).not.toBeInTheDocument();
    expect(cursors).toEqual([null, 'cursor-page-2']);
  });

  it('renders empty state and English copy', async () => {
    await i18n.changeLanguage('en');
    server.use(http.get('*/api/v1/audit/my-access-log', () => HttpResponse.json({ items: [], nextCursor: null })));

    renderApp('/my-access-log', 'patient');

    expect(await screen.findByRole('heading', { level: 1, name: 'Record access history' })).toBeInTheDocument();
    expect(await screen.findByText('No record accesses in the last 12 months.')).toBeInTheDocument();
  });

  it('works for a patient whose token has no fhirUser claim, as real Keycloak issues it', async () => {
    const original = MOCK_USERS.patient;
    MOCK_USERS.patient = { ...original, fhirUser: undefined };
    try {
      const urls: string[] = [];
      server.use(
        http.get('*/api/v1/audit/my-access-log', ({ request }) => {
          urls.push(new URL(request.url).search);
          return HttpResponse.json({
            items: [
              {
                occurredAt: '2026-12-22T02:02:00Z',
                actorRole: 'nurse',
                actorName: null,
                department: null,
                action: 'search',
                purposeOfUse: 'TREAT',
                emergencyAccess: false,
                dpoReviewStatus: null,
              },
            ],
            nextCursor: null,
          });
        }),
      );

      renderApp('/my-access-log', 'patient');

      expect(await screen.findByText('Tìm trong hồ sơ')).toBeInTheDocument();
      // The server takes the patient from the identity link; the page never sends an id.
      expect(urls).toEqual(['?limit=20']);
    } finally {
      MOCK_USERS.patient = original;
    }
  });

  it('shows a loading state, then only the error when the first page fails', async () => {
    let requested = false;
    let fail: () => void = () => undefined;
    const gate = new Promise<void>((resolve) => {
      fail = resolve;
    });
    server.use(
      http.get('*/api/v1/audit/my-access-log', async () => {
        requested = true;
        await gate;
        return HttpResponse.json(
          { title: 'Internal error', status: 500, code: 'internal-error', detail: 'Synthetic failure' },
          { status: 500, headers: { 'Content-Type': 'application/problem+json' } },
        );
      }),
    );

    renderApp('/my-access-log', 'patient');

    // The route itself loads lazily with the same text, so wait for the page's request.
    await waitFor(() => expect(requested).toBe(true));
    expect(screen.getByText(i18n.t('common.loading'))).toBeInTheDocument();
    fail();
    expect(await screen.findByText(/Synthetic failure/)).toBeInTheDocument();
    expect(screen.queryByRole('table')).not.toBeInTheDocument();
    expect(screen.queryByText('Chưa có lượt truy cập hồ sơ nào trong 12 tháng qua.')).not.toBeInTheDocument();
  });

  it('rejects non-patient roles from /my-access-log', async () => {
    renderApp('/my-access-log', 'doctor');
    expect(await screen.findByText('Bạn không có quyền xem trang này.')).toBeInTheDocument();
  });
});
