import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { AuditRecord } from '@/api/audit';
import type { Role } from '@/auth/roles';
import { resetMockDb } from '@/mocks/handlers';
import { server } from '@/mocks/server';
import { renderApp } from '@/test/render';

const BASE = '/api/v1/audit';

const PATIENT_ID = '00000000-0000-4000-8000-000000000001';

const EXPORT_ID = '00000000-0000-4000-8000-000000000002';

const REASON = 'Synthetic emergency access reason.';

const RECORD: AuditRecord = {
  eventId: 'synthetic-event-001',
  occurredAt: '2026-11-20T02:00:00Z',
  service: 'clinical',
  actor: {
    subject: 'synthetic-actor',
    role: 'doctor',
  },
  patientId: PATIENT_ID,
  resource: `Patient/${PATIENT_ID}`,
  action: 'read',
  outcome: 'success',
  purposeOfUse: 'ETREAT',
  reason: REASON,
};

beforeEach(() => resetMockDb());

describe('audit query (WEB-26, A1)', () => {
  it('allows a DPO to search audit records by patient and see the reason', async () => {
    const user = userEvent.setup();

    renderApp('/audit', 'dpo');

    await user.type(await within(await screen.findByRole('tabpanel')).findByLabelText('ID bệnh nhân'), PATIENT_ID);

    await user.click(screen.getByRole('button', { name: 'Tìm kiếm' }));

    expect(await screen.findByText('synthetic-doctor-001')).toBeInTheDocument();

    const table = screen.getByRole('table', {
      hidden: false,
    });

    expect(within(table).getByText(REASON)).toBeInTheDocument();
  });

  it('does not expose patient filters or audit reasons to an admin', async () => {
    const user = userEvent.setup();

    server.use(
      http.get(`${BASE}/events`, ({ request }) => {
        expect(new URL(request.url).searchParams.has('patientId')).toBe(false);

        // Even an unexpected reason in the response must not
        // be rendered in the restricted admin view.
        return HttpResponse.json({
          items: [RECORD],
          nextCursor: null,
        });
      }),
    );

    renderApp('/audit', 'admin');

    await screen.findByRole('heading', {
      name: 'Quản lý nhật ký kiểm tra',
    });

    expect(
      screen.queryByRole('textbox', {
        name: 'ID bệnh nhân',
      }),
    ).not.toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Tìm kiếm' }));

    expect(await screen.findByText('synthetic-actor')).toBeInTheDocument();

    const table = screen.getByRole('table');

    expect(within(table).queryByText(REASON)).not.toBeInTheDocument();

    expect(
      within(table).queryByRole('columnheader', {
        name: 'Lý do',
      }),
    ).not.toBeInTheDocument();
  });

  it('keeps audit records read-only for administrators', async () => {
    const user = userEvent.setup();

    server.use(
      http.get(`${BASE}/events`, () =>
        HttpResponse.json({
          items: [RECORD],
          nextCursor: null,
        }),
      ),
    );

    renderApp('/audit', 'admin');

    await user.click(await screen.findByRole('button', { name: 'Tìm kiếm' }));

    expect(await screen.findByText('synthetic-actor')).toBeInTheDocument();

    const table = screen.getByRole('table');
    const row = screen.getByText('synthetic-actor').closest('tr')!;

    expect(within(row).queryAllByRole('button')).toHaveLength(0);
    expect(within(row).queryAllByRole('textbox')).toHaveLength(0);
    expect(within(row).queryAllByRole('checkbox')).toHaveLength(0);
    expect(table.querySelector('[contenteditable="true"]')).toBeNull();
  });

  it('rejects a query range over 90 days without calling A1', async () => {
    const user = userEvent.setup();
    const requested = vi.fn();

    server.use(
      http.get(`${BASE}/events`, () => {
        requested();

        return HttpResponse.json({
          items: [],
          nextCursor: null,
        });
      }),
    );

    renderApp('/audit', 'dpo');

    const search = await screen.findByRole('button', {
      name: 'Tìm kiếm',
    });

    const form = search.closest('form')!;

    fireEvent.change(within(form).getByLabelText(/^Từ thời điểm\s*\*?$/), { target: { value: '2026-01-01T00:00' } });

    fireEvent.change(within(form).getByLabelText(/^Đến thời điểm\s*\*?$/), { target: { value: '2026-05-01T00:00' } });

    await user.click(search);

    expect(await screen.findByText('Khoảng thời gian không được vượt quá 90 ngày.')).toBeInTheDocument();

    expect(requested).not.toHaveBeenCalled();
  });

  it('loads the next page using the cursor and the same filters', async () => {
    const user = userEvent.setup();
    const requests: URLSearchParams[] = [];

    server.use(
      http.get(`${BASE}/events`, ({ request }) => {
        const qs = new URL(request.url).searchParams;
        requests.push(qs);

        if (qs.get('cursor') === 'next-page') {
          return HttpResponse.json({
            items: [
              {
                ...RECORD,
                eventId: 'synthetic-event-002',
                actor: {
                  subject: 'synthetic-second-actor',
                  role: 'doctor',
                },
              },
            ],
            nextCursor: null,
          });
        }

        return HttpResponse.json({
          items: [RECORD],
          nextCursor: 'next-page',
        });
      }),
    );

    renderApp('/audit', 'dpo');

    await user.click(await screen.findByRole('button', { name: 'Tìm kiếm' }));

    expect(await screen.findByText('synthetic-actor')).toBeInTheDocument();

    await user.click(await screen.findByRole('button', { name: 'Xem thêm' }));

    expect(await screen.findByText('synthetic-second-actor')).toBeInTheDocument();

    expect(requests).toHaveLength(2);
    expect(requests[1]?.get('cursor')).toBe('next-page');
    expect(requests[1]?.get('from')).toBe(requests[0]?.get('from'));
    expect(requests[1]?.get('to')).toBe(requests[0]?.get('to'));
  });

  it('preserves loaded rows and retries the same cursor after a pagination error', async () => {
    const user = userEvent.setup();
    let attempts = 0;

    server.use(
      http.get(`${BASE}/events`, ({ request }) => {
        const cursor = new URL(request.url).searchParams.get('cursor');
        if (!cursor) return HttpResponse.json({ items: [RECORD], nextCursor: 'next-page' });

        expect(cursor).toBe('next-page');
        if (++attempts === 1) {
          return HttpResponse.json({ code: 'unavailable', detail: 'Synthetic page failure.' }, { status: 503 });
        }

        return HttpResponse.json({
          items: [{ ...RECORD, eventId: 'synthetic-event-002', service: 'scheduling' }],
          nextCursor: null,
        });
      }),
    );

    renderApp('/audit', 'dpo');
    await user.click(await screen.findByRole('button', { name: 'Tìm kiếm' }));
    await user.click(await screen.findByRole('button', { name: 'Xem thêm' }));

    expect(await screen.findByText('Synthetic page failure.')).toBeInTheDocument();
    expect(within(screen.getByRole('table')).getByText('clinical')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Xem thêm' }));
    expect(await screen.findByText('scheduling')).toBeInTheDocument();
    expect(within(screen.getByRole('table')).getByText('clinical')).toBeInTheDocument();
  });

  it('shows the standard API error when the search fails', async () => {
    const user = userEvent.setup();

    server.use(
      http.get(`${BASE}/events`, () =>
        HttpResponse.json(
          {
            code: 'forbidden',
            detail: 'Synthetic audit query refusal.',
          },
          { status: 403 },
        ),
      ),
    );

    renderApp('/audit', 'admin');

    await user.click(await screen.findByRole('button', { name: 'Tìm kiếm' }));

    expect(await screen.findByText('Synthetic audit query refusal.')).toBeInTheDocument();
  });

  it.each<Role>(['patient', 'doctor', 'nurse'])('rejects direct access for the %s role', async (role) => {
    renderApp('/audit', role);

    expect(await screen.findByText('Bạn không có quyền xem trang này.')).toBeInTheDocument();

    expect(
      screen.queryByRole('heading', {
        name: 'Quản lý nhật ký kiểm tra',
      }),
    ).not.toBeInTheDocument();
  });
});

describe('audit export (WEB-26, A2/A3)', () => {
  async function submitExport(role: 'admin' | 'dpo') {
    const user = userEvent.setup();
    renderApp('/audit', role);
    await user.click(await screen.findByRole('tab', { name: 'Xuất báo cáo CSV' }));
    await user.type(screen.getByRole('textbox', { name: 'Mục đích xuất báo cáo' }), 'Synthetic report');
    await user.click(screen.getByRole('button', { name: 'Tạo báo cáo CSV' }));
    return user;
  }

  it.each(['dpo', 'admin'] as const)('downloads CSV for a %s-owned export', async (role) => {
    const objectUrl = 'blob:https://shp.example.org/synthetic-export';
    const createObjectURL = vi.fn<(blob: Blob) => string>(() => objectUrl);
    const revokeObjectURL = vi.fn();
    const originalUrl = globalThis.URL;
    vi.stubGlobal(
      'URL',
      class extends originalUrl {
        static createObjectURL = createObjectURL;
        static revokeObjectURL = revokeObjectURL;
      },
    );
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
      expect(this.href).toBe(objectUrl);
      expect(this.download).toBe('audit-export.csv');
    });

    try {
      const user = await submitExport(role);
      await screen.findByText('Đang chờ xử lý');
      await user.click(screen.getByRole('button', { name: 'Làm mới' }));
      await screen.findByText('Đang tạo báo cáo');
      await user.click(screen.getByRole('button', { name: 'Làm mới' }));
      await user.click(await screen.findByRole('button', { name: 'Tải CSV' }));

      await waitFor(() => expect(click).toHaveBeenCalledTimes(1));
      const blob = createObjectURL.mock.calls[0]![0] as Blob;
      expect(blob.type).toMatch(/^text\/csv/);
      const csv =
        typeof blob.text === 'function'
          ? await blob.text()
          : await new Promise<string>((resolve, reject) => {
              const reader = new FileReader();
              reader.onload = () => resolve(String(reader.result));
              reader.onerror = () => reject(reader.error);
              reader.readAsText(blob);
            });

      expect(csv).toContain('synthetic-doctor-001');
      expect(csv).toContain(role === 'dpo' ? REASON : 'synthetic-nurse-001');
      if (role === 'admin') expect(csv).not.toContain(REASON);
      await waitFor(() => expect(revokeObjectURL).toHaveBeenCalledWith(objectUrl));
    } finally {
      click.mockRestore();
      vi.unstubAllGlobals();
    }
  });

  it('retries a failed status check without creating a new export', async () => {
    const create = vi.fn(() => HttpResponse.json({ exportId: EXPORT_ID }, { status: 202 }));
    let checks = 0;
    server.use(
      http.post(`${BASE}/exports`, () => create()),
      http.get(`${BASE}/exports/:id`, ({ params }) => {
        expect(params.id).toBe(EXPORT_ID);
        return ++checks === 1
          ? HttpResponse.json({ code: 'unavailable', detail: 'Synthetic status failure.' }, { status: 503 })
          : HttpResponse.json({ exportId: EXPORT_ID, status: 'COMPLETED' });
      }),
    );

    const user = await submitExport('admin');
    expect(await screen.findByText('Synthetic status failure.')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Làm mới' }));

    expect(await screen.findByText('Hoàn thành')).toBeInTheDocument();
    expect(create).toHaveBeenCalledTimes(1);
    expect(checks).toBe(2);
  });

  it('requires a purpose before creating a CSV export', async () => {
    const user = userEvent.setup();
    const requested = vi.fn();

    server.use(
      http.post(`${BASE}/exports`, () => {
        requested();

        return HttpResponse.json({ exportId: EXPORT_ID }, { status: 202 });
      }),
    );

    renderApp('/audit', 'admin');

    await user.click(
      await screen.findByRole('tab', {
        name: 'Xuất báo cáo CSV',
      }),
    );

    await user.click(
      screen.getByRole('button', {
        name: 'Tạo báo cáo CSV',
      }),
    );

    expect(await screen.findByText('Nhập mục đích từ 1 đến 500 ký tự.')).toBeInTheDocument();

    expect(requested).not.toHaveBeenCalled();
  });

  it('creates an admin CSV export without a patient filter and reads its status', async () => {
    const user = userEvent.setup();
    const created = vi.fn();

    server.use(
      http.post(`${BASE}/exports`, async ({ request }) => {
        created(await request.json());

        return HttpResponse.json({ exportId: EXPORT_ID }, { status: 202 });
      }),

      http.get(`${BASE}/exports/:id`, () =>
        HttpResponse.json({
          exportId: EXPORT_ID,
          status: 'COMPLETED',
          rowCount: 4,
        }),
      ),
    );

    renderApp('/audit', 'admin');

    await user.click(
      await screen.findByRole('tab', {
        name: 'Xuất báo cáo CSV',
      }),
    );

    await user.type(
      screen.getByRole('textbox', {
        name: 'Mục đích xuất báo cáo',
      }),
      'Synthetic compliance report',
    );

    await user.click(
      screen.getByRole('button', {
        name: 'Tạo báo cáo CSV',
      }),
    );

    expect(await screen.findByText('Hoàn thành')).toBeInTheDocument();

    expect(screen.getByText('Số bản ghi: 4')).toBeInTheDocument();

    expect(created).toHaveBeenCalledTimes(1);

    const body = created.mock.calls[0]?.[0];

    expect(body).toMatchObject({
      format: 'csv',
      purpose: 'Synthetic compliance report',
    });

    expect(body).not.toHaveProperty('patientId');

    expect(screen.getByRole('button', { name: 'Tải CSV' })).toBeInTheDocument();
  });

  it('rejects an export range over 366 days', async () => {
    const user = userEvent.setup();
    const requested = vi.fn();

    server.use(
      http.post(`${BASE}/exports`, () => {
        requested();

        return HttpResponse.json({ exportId: EXPORT_ID }, { status: 202 });
      }),
    );

    renderApp('/audit', 'admin');

    await user.click(
      await screen.findByRole('tab', {
        name: 'Xuất báo cáo CSV',
      }),
    );

    const button = screen.getByRole('button', {
      name: 'Tạo báo cáo CSV',
    });

    const form = button.closest('form')!;

    fireEvent.change(within(form).getByLabelText(/^Từ thời điểm\s*\*?$/), { target: { value: '2025-01-01T00:00' } });

    fireEvent.change(within(form).getByLabelText(/^Đến thời điểm\s*\*?$/), { target: { value: '2026-12-01T00:00' } });

    await user.type(
      screen.getByRole('textbox', {
        name: 'Mục đích xuất báo cáo',
      }),
      'Synthetic report',
    );

    await user.click(button);

    expect(await screen.findByText('Khoảng thời gian không được vượt quá 366 ngày.')).toBeInTheDocument();

    expect(requested).not.toHaveBeenCalled();
  });
});

describe('break-glass review (WEB-26, A5/A6)', () => {
  it('lets an admin list pending sessions without reasons or review actions', async () => {
    const user = userEvent.setup();

    renderApp('/audit', 'admin');

    await user.click(
      await screen.findByRole('tab', {
        name: 'Truy cập khẩn cấp',
      }),
    );

    expect(await screen.findByText('synthetic-doctor-002')).toBeInTheDocument();

    expect(screen.queryByText(REASON)).not.toBeInTheDocument();

    expect(screen.queryByRole('button', { name: 'Đánh giá' })).not.toBeInTheDocument();
  });

  it('records a DPO decision and removes the acknowledged session', async () => {
    const user = userEvent.setup();

    renderApp('/audit', 'dpo');

    await user.click(
      await screen.findByRole('tab', {
        name: 'Truy cập khẩn cấp',
      }),
    );

    const reason = await screen.findByText(REASON);
    const row = reason.closest('tr')!;

    await user.click(within(row).getByRole('button', { name: 'Đánh giá' }));

    const dialog = await screen.findByRole('dialog');

    await user.click(
      within(dialog).getByRole('radio', {
        name: 'Không hợp lý',
      }),
    );

    await user.type(
      within(dialog).getByRole('textbox', {
        name: 'Ghi chú đánh giá',
      }),
      'Synthetic review note.',
    );

    await user.click(
      within(dialog).getByRole('button', {
        name: 'Xác nhận đánh giá',
      }),
    );

    expect(await screen.findByText('Đã ghi nhận kết quả đánh giá.')).toBeInTheDocument();

    await waitFor(() => {
      expect(screen.queryByText(REASON)).not.toBeInTheDocument();
    });
  });

  it('requires a decision and a non-empty review note', async () => {
    const user = userEvent.setup();
    const requested = vi.fn();

    server.use(
      http.put(`${BASE}/break-glass/:id`, () => {
        requested();

        return HttpResponse.json({});
      }),
    );

    renderApp('/audit', 'dpo');

    await user.click(
      await screen.findByRole('tab', {
        name: 'Truy cập khẩn cấp',
      }),
    );

    const reason = await screen.findByText(REASON);

    await user.click(
      within(reason.closest('tr')!).getByRole('button', {
        name: 'Đánh giá',
      }),
    );

    const dialog = await screen.findByRole('dialog');

    await user.click(
      within(dialog).getByRole('button', {
        name: 'Xác nhận đánh giá',
      }),
    );

    expect(within(dialog).getByText('Vui lòng chọn kết quả đánh giá.')).toBeInTheDocument();

    expect(within(dialog).getByText('Nhập ghi chú từ 1 đến 1.000 ký tự.')).toBeInTheDocument();

    expect(requested).not.toHaveBeenCalled();
  });

  it('shows a stale-version error and reloads pending sessions', async () => {
    const user = userEvent.setup();
    const requests = vi.fn();

    server.use(
      http.put(`${BASE}/break-glass/:id`, ({ request }) => {
        requests(request.headers.get('If-Match'));

        return HttpResponse.json(
          {
            code: 'version-conflict',
            detail: 'Synthetic review version conflict.',
          },
          { status: 412 },
        );
      }),
    );

    renderApp('/audit', 'dpo');

    await user.click(
      await screen.findByRole('tab', {
        name: 'Truy cập khẩn cấp',
      }),
    );

    const reason = await screen.findByText(REASON);

    await user.click(
      within(reason.closest('tr')!).getByRole('button', {
        name: 'Đánh giá',
      }),
    );

    const dialog = await screen.findByRole('dialog');

    await user.click(
      within(dialog).getByRole('radio', {
        name: 'Hợp lý',
      }),
    );

    await user.type(
      within(dialog).getByRole('textbox', {
        name: 'Ghi chú đánh giá',
      }),
      'Synthetic review note.',
    );

    await user.click(
      within(dialog).getByRole('button', {
        name: 'Xác nhận đánh giá',
      }),
    );

    expect(await screen.findByText('Synthetic review version conflict.')).toBeInTheDocument();

    await waitFor(() => {
      expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    });

    expect(requests).toHaveBeenCalledTimes(1);
    expect(requests).toHaveBeenCalledWith('W/"1"');
  });
});
