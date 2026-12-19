import { MantineProvider } from '@mantine/core';
import { QueryClientProvider } from '@tanstack/react-query';
import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { MemoryRouter } from 'react-router-dom';
import { beforeEach, describe, expect, it } from 'vitest';
import { signInMock } from '@/auth/session';
import { server } from '@/mocks/server';
import { createQueryClient } from '@/queryClient';
import { theme } from '@/theme';
import { BookingChatbotWidget } from './BookingChatbotWidget';

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

function renderWidget(defaultOpen = true) {
  signInMock('patient');
  const queryClient = createQueryClient();
  queryClient.setDefaultOptions({ queries: { retry: false, staleTime: 0 } });
  return render(
    <MantineProvider theme={theme}>
      <QueryClientProvider client={queryClient}>
        <MemoryRouter initialEntries={['/']}>
          <BookingChatbotWidget defaultOpen={defaultOpen} />
        </MemoryRouter>
      </QueryClientProvider>
    </MantineProvider>,
  );
}

beforeEach(() => {
  signInMock('patient');
});

describe('BookingChatbotWidget (WEB-34)', () => {
  it('opens from the launcher button, sends a message, and renders reply with clickable slot options', async () => {
    const user = userEvent.setup();
    let seenBody: unknown;

    server.use(
      http.post('/api/v1/ai/booking/chat', async ({ request }) => {
        seenBody = await request.json();
        return HttpResponse.json({
          conversationId: 'conv-1',
          reply: 'Có 2 khung giờ Tim mạch trống sáng thứ Năm:',
          options: [
            { slotId: 'slot-1', label: 'Thứ Năm, 03/12, 08:15 — BS. Lê Minh Quân' },
            { slotId: 'slot-2', label: 'Thứ Năm, 03/12, 09:00 — BS. Lê Minh Quân' },
          ],
          pendingAction: null,
        });
      }),
    );

    renderWidget(false);
    await user.click(screen.getByRole('button', { name: 'Mở trợ lý AI' }));

    const input = screen.getByLabelText('Nhập yêu cầu đặt lịch');
    await user.type(input, 'Tôi muốn khám Tim mạch sáng thứ Năm');
    await user.click(screen.getByRole('button', { name: 'Gửi' }));

    expect(await screen.findByText('Có 2 khung giờ Tim mạch trống sáng thứ Năm:')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Thứ Năm, 03/12, 08:15 — BS. Lê Minh Quân' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Thứ Năm, 03/12, 09:00 — BS. Lê Minh Quân' })).toBeInTheDocument();
    expect(seenBody).toEqual({
      conversationId: null,
      message: 'Tôi muốn khám Tim mạch sáng thứ Năm',
    });
  });

  it('clicks a slot option, shows pendingAction confirmation card without auto-confirming, and confirms with Idempotency-Key', async () => {
    const user = userEvent.setup();
    const chatBodies: unknown[] = [];
    let confirmCalls = 0;
    let seenIdemKey: string | null = null;
    let seenActionId: string | undefined;

    server.use(
      http.post('/api/v1/ai/booking/chat', async ({ request }) => {
        const body = (await request.json()) as { conversationId: string | null; message: string };
        chatBodies.push(body);
        if (chatBodies.length === 1) {
          return HttpResponse.json({
            conversationId: 'conv-2',
            reply: 'Bạn chọn khung giờ nào?',
            options: [{ slotId: 'slot-10', label: 'Thứ Năm, 03/12, 08:15 — BS. Lê Minh Quân' }],
            pendingAction: null,
          });
        }
        return HttpResponse.json({
          conversationId: 'conv-2',
          reply: 'Vui lòng xác nhận đặt lịch bên dưới.',
          options: [],
          pendingAction: {
            actionId: 'act-42',
            summary: 'Đặt lịch Tim mạch 08:15 ngày 03/12 với BS. Lê Minh Quân',
            expiresAt: '2026-12-03T01:20:00Z',
          },
        });
      }),
      http.post('/api/v1/ai/booking/actions/:actionId/confirm', ({ params, request }) => {
        confirmCalls++;
        seenActionId = String(params.actionId);
        seenIdemKey = request.headers.get('Idempotency-Key');
        return HttpResponse.json({
          status: 'done',
          result: { resourceType: 'Appointment', id: 'appt-99', status: 'booked' },
        });
      }),
    );

    renderWidget(true);
    await user.type(screen.getByLabelText('Nhập yêu cầu đặt lịch'), 'Khám Tim mạch');
    await user.click(screen.getByRole('button', { name: 'Gửi' }));

    const optionBtn = await screen.findByRole('button', { name: 'Thứ Năm, 03/12, 08:15 — BS. Lê Minh Quân' });
    await user.click(optionBtn);

    expect(await screen.findByText('Đặt lịch Tim mạch 08:15 ngày 03/12 với BS. Lê Minh Quân')).toBeInTheDocument();
    expect(screen.getByText(/Hiệu lực đến/)).toBeInTheDocument();
    // AC-14.1: must never auto-confirm before the user clicks Confirm.
    expect(confirmCalls).toBe(0);
    expect(chatBodies[1]).toEqual({
      conversationId: 'conv-2',
      message: 'Thứ Năm, 03/12, 08:15 — BS. Lê Minh Quân',
    });

    await user.click(screen.getByRole('button', { name: 'Xác nhận' }));

    expect(await screen.findByText('Đã xác nhận thành công')).toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'Xem lịch hẹn của tôi' })).toHaveAttribute('href', '/appointments');
    expect(confirmCalls).toBe(1);
    expect(seenActionId).toBe('act-42');
    expect(seenIdemKey).toMatch(UUID_RE);
  });

  it('shows unavailable notice and standard booking form fallback link on 503 ai-unavailable', async () => {
    const user = userEvent.setup();
    server.use(
      http.post('/api/v1/ai/booking/chat', () =>
        HttpResponse.json(
          {
            code: 'ai-unavailable',
            detail: 'All models unavailable',
            fallback: { type: 'booking-form', url: '/booking' },
          },
          { status: 503 },
        ),
      ),
    );

    renderWidget(true);
    await user.type(screen.getByLabelText('Nhập yêu cầu đặt lịch'), 'Đặt lịch khám');
    await user.click(screen.getByRole('button', { name: 'Gửi' }));

    expect(await screen.findByText('Trợ lý đặt lịch hiện tạm ngừng hoạt động')).toBeInTheDocument();
    const fallbackLink = screen.getByRole('link', { name: 'Mở biểu mẫu đặt lịch' });
    expect(fallbackLink).toHaveAttribute('href', '/booking');
  });

  it('sanitizes external or protocol-relative fallback.url to /booking on 503 ai-unavailable', async () => {
    const user = userEvent.setup();
    server.use(
      http.post('/api/v1/ai/booking/chat', () =>
        HttpResponse.json(
          {
            code: 'ai-unavailable',
            detail: 'All models unavailable',
            fallback: { type: 'booking-form', url: '//evil.example/phish' },
          },
          { status: 503 },
        ),
      ),
    );

    renderWidget(true);
    await user.type(screen.getByLabelText('Nhập yêu cầu đặt lịch'), 'Đặt lịch khám');
    await user.click(screen.getByRole('button', { name: 'Gửi' }));

    const fallbackLink = await screen.findByRole('link', { name: 'Mở biểu mẫu đặt lịch' });
    expect(fallbackLink).toHaveAttribute('href', '/booking');
  });

  it('handles 422 confirmation-expired by clearing the pending action and prompting to ask again', async () => {
    const user = userEvent.setup();
    server.use(
      http.post('/api/v1/ai/booking/chat', () =>
        HttpResponse.json({
          conversationId: 'conv-exp',
          reply: 'Xác nhận đặt lịch này nhé?',
          options: [],
          pendingAction: {
            actionId: 'act-expired',
            summary: 'Đặt lịch Nội tổng quát 09:00 ngày 04/12',
            expiresAt: '2026-12-03T01:00:00Z',
          },
        }),
      ),
      http.post('/api/v1/ai/booking/actions/:actionId/confirm', () =>
        HttpResponse.json({ code: 'confirmation-expired', detail: 'Confirmation expired' }, { status: 422 }),
      ),
    );

    renderWidget(true);
    await user.type(screen.getByLabelText('Nhập yêu cầu đặt lịch'), 'Đặt lịch Nội');
    await user.click(screen.getByRole('button', { name: 'Gửi' }));

    await screen.findByRole('button', { name: 'Xác nhận' });
    await user.click(screen.getByRole('button', { name: 'Xác nhận' }));

    expect(await screen.findByText('Yêu cầu xác nhận đã hết hạn')).toBeInTheDocument();
    await waitFor(() => expect(screen.queryByRole('button', { name: 'Xác nhận' })).not.toBeInTheDocument());
  });

  it('handles 409 slot conflict and renders refreshed alternative slot options', async () => {
    const user = userEvent.setup();
    server.use(
      http.post('/api/v1/ai/booking/chat', () =>
        HttpResponse.json({
          conversationId: 'conv-409',
          reply: 'Xác nhận đặt lịch này nhé?',
          options: [],
          pendingAction: {
            actionId: 'act-conflict',
            summary: 'Đặt lịch Tim mạch 08:15 ngày 03/12',
            expiresAt: '2026-12-03T01:20:00Z',
          },
        }),
      ),
      http.post('/api/v1/ai/booking/actions/:actionId/confirm', () =>
        HttpResponse.json(
          {
            code: 'slot-unavailable',
            detail: 'Slot already booked',
            options: [
              { slotId: 'slot-alt-1', label: 'Thứ Năm, 03/12, 09:30 — BS. Lê Minh Quân' },
              { slotId: 'slot-alt-2', label: 'Thứ Năm, 03/12, 10:00 — BS. Lê Minh Quân' },
            ],
          },
          { status: 409 },
        ),
      ),
    );

    renderWidget(true);
    await user.type(screen.getByLabelText('Nhập yêu cầu đặt lịch'), 'Đặt 08:15');
    await user.click(screen.getByRole('button', { name: 'Gửi' }));

    await screen.findByRole('button', { name: 'Xác nhận' });
    await user.click(screen.getByRole('button', { name: 'Xác nhận' }));

    expect(await screen.findByText(/Khung giờ vừa được đặt mất/)).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Thứ Năm, 03/12, 09:30 — BS. Lê Minh Quân' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Thứ Năm, 03/12, 10:00 — BS. Lê Minh Quân' })).toBeInTheDocument();
  });

  it('handles conflict payload returned with HTTP 200 status=conflict (api_booking.py shape)', async () => {
    const user = userEvent.setup();
    server.use(
      http.post('/api/v1/ai/booking/chat', () =>
        HttpResponse.json({
          conversationId: 'conv-c200',
          reply: 'Xác nhận đặt lịch này nhé?',
          options: [],
          pendingAction: {
            actionId: 'act-c200',
            summary: 'Đặt lịch Tim mạch 08:15 ngày 03/12',
            expiresAt: '2026-12-03T01:20:00Z',
          },
        }),
      ),
      http.post('/api/v1/ai/booking/actions/:actionId/confirm', () =>
        HttpResponse.json({
          status: 'conflict',
          options: [{ slotId: 'slot-alt-3', label: 'Thứ Sáu, 04/12, 08:00 — BS. Trần Thu Hà' }],
        }),
      ),
    );

    renderWidget(true);
    await user.type(screen.getByLabelText('Nhập yêu cầu đặt lịch'), 'Đặt 08:15');
    await user.click(screen.getByRole('button', { name: 'Gửi' }));

    await screen.findByRole('button', { name: 'Xác nhận' });
    await user.click(screen.getByRole('button', { name: 'Xác nhận' }));

    expect(await screen.findByText(/Khung giờ vừa được đặt mất/)).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Thứ Sáu, 04/12, 08:00 — BS. Trần Thu Hà' })).toBeInTheDocument();
  });

  it('dismisses pendingAction without calling confirm when Cancel is clicked', async () => {
    const user = userEvent.setup();
    let confirmCalls = 0;

    server.use(
      http.post('/api/v1/ai/booking/chat', () =>
        HttpResponse.json({
          conversationId: 'conv-dismiss',
          reply: 'Xác nhận đặt lịch này nhé?',
          options: [],
          pendingAction: {
            actionId: 'act-dismiss',
            summary: 'Đặt lịch Da liễu 10:00 ngày 05/12',
            expiresAt: '2026-12-03T01:20:00Z',
          },
        }),
      ),
      http.post('/api/v1/ai/booking/actions/:actionId/confirm', () => {
        confirmCalls++;
        return HttpResponse.json({ status: 'done', result: {} });
      }),
    );

    renderWidget(true);
    await user.type(screen.getByLabelText('Nhập yêu cầu đặt lịch'), 'Đặt lịch Da liễu');
    await user.click(screen.getByRole('button', { name: 'Gửi' }));

    await screen.findByRole('button', { name: 'Hủy bỏ' });
    await user.click(screen.getByRole('button', { name: 'Hủy bỏ' }));

    expect(await screen.findByText(/Đã hủy đề xuất/)).toBeInTheDocument();
    expect(confirmCalls).toBe(0);
    expect(screen.queryByRole('button', { name: 'Xác nhận' })).not.toBeInTheDocument();
  });
});
