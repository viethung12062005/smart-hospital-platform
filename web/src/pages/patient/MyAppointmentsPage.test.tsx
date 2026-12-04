import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http } from 'msw';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { mockDb, resetMockDb } from '@/mocks/handlers';
import { server } from '@/mocks/server';
import { renderApp } from '@/test/render';

// Wednesday 04/11/2026 09:00 local system time: a-001 is at 09:00 on Friday 06/11/2026.
beforeEach(() => {
  vi.useFakeTimers({ toFake: ['Date'] });
  vi.setSystemTime(new Date(2026, 10, 4, 9, 0, 0));
  resetMockDb();
});
afterEach(() => {
  vi.useRealTimers();
});

function oneHourBefore(appointmentId: string): Date {
  const start = mockDb().appointments.find((a) => a.id === appointmentId)!.start!;
  return new Date(Date.parse(start) - 60 * 60 * 1000);
}

describe('MyAppointmentsPage (WEB-05)', () => {
  it('views upcoming and past appointments and loads S12 appointment details', async () => {
    const user = userEvent.setup();
    renderApp('/appointments', 'patient');

    expect(await screen.findByRole('tab', { name: 'Sắp tới (1)' })).toBeInTheDocument();
    expect(screen.getByRole('tab', { name: 'Đã qua (2)' })).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Xem' }));
    const dialog = await screen.findByRole('dialog', { name: 'Chi tiết lịch hẹn' });
    expect(await within(dialog).findByText('Đau ngực khi gắng sức')).toBeInTheDocument();
    expect(within(dialog).getByText('BS. Lê Minh Quân')).toBeInTheDocument();

    await user.click(within(dialog).getByRole('button', { name: 'Đóng' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

    await user.click(screen.getByRole('tab', { name: 'Đã qua (2)' }));
    const viewButtons = await screen.findAllByRole('button', { name: 'Xem' });
    await user.click(viewButtons[1]!);
    const pastDialog = await screen.findByRole('dialog', { name: 'Chi tiết lịch hẹn' });
    expect(await within(pastDialog).findByText('Ngứa da')).toBeInTheDocument();
  });

  it('shows proactive < 2h warning and clear message on 422 cancellation-too-late', async () => {
    const user = userEvent.setup();
    vi.setSystemTime(oneHourBefore('a-001'));
    renderApp('/appointments', 'patient');

    await user.click(await screen.findByRole('button', { name: 'Hủy lịch' }));
    const dialog = await screen.findByRole('dialog', { name: 'Hủy lịch hẹn' });
    expect(within(dialog).getByText('Sắp đến giờ khám (còn dưới 2 giờ)')).toBeInTheDocument();
    expect(
      within(dialog).getByText(/Còn dưới 2 giờ trước giờ khám\. Theo quy định, bệnh nhân không thể tự hủy/),
    ).toBeInTheDocument();

    await user.click(within(dialog).getByRole('button', { name: 'Hủy lịch' }));

    expect(await within(dialog).findByText('Chỉ hủy được trước giờ khám ít nhất 2 giờ.')).toBeInTheDocument();
    expect(within(dialog).getByText(/Lịch hẹn vẫn được giữ nguyên vì đã quá thời hạn tự hủy/)).toBeInTheDocument();
    expect(mockDb().appointments.find((a) => a.id === 'a-001')?.status).toBe('booked');
  });

  it('reschedules an appointment atomically even when the patient has 3 upcoming appointments (BR-03)', async () => {
    const user = userEvent.setup();
    // Add 2 more upcoming appointments for p-001 so they have 3 upcoming total.
    const existing = mockDb().appointments.find((a) => a.id === 'a-001')!;
    mockDb().appointments.push({ ...existing, id: 'a-extra-1' }, { ...existing, id: 'a-extra-2' });

    let seenIfMatch: string | null = null;
    let seenIdemKey: string | null = null;
    server.use(
      http.post('/fhir/Appointment/:id/$reschedule', async ({ request }) => {
        seenIfMatch = request.headers.get('If-Match');
        seenIdemKey = request.headers.get('Idempotency-Key');
        return undefined; // fall through to the default MSW handler
      }),
    );

    renderApp('/appointments', 'patient');

    const rescheduleButtons = await screen.findAllByRole('button', { name: 'Đổi lịch' });
    await user.click(rescheduleButtons[0]!);
    const dialog = await screen.findByRole('dialog', { name: 'Đổi lịch hẹn' });

    const options = await within(dialog).findAllByRole('option');
    await user.click(options[0]!);
    await user.click(within(dialog).getByRole('button', { name: 'Xác nhận đổi lịch' }));

    expect(await screen.findByText('Đã đổi lịch hẹn')).toBeInTheDocument();
    expect(seenIfMatch).toBe('W/"1"');
    expect(seenIdemKey).toBeTruthy();

    await waitFor(() => expect(mockDb().appointments.find((a) => a.id === 'a-001')?.status).toBe('cancelled'));
    expect(mockDb().appointments.find((a) => a.id === 'a-001')?.cancelationReason?.coding?.[0]?.code).toBe(
      'rescheduled',
    );
    const created = mockDb().appointments.find((a) =>
      a.extension?.some((e) => e.valueReference?.reference === 'Appointment/a-001'),
    );
    expect(created?.status).toBe('booked');
  });

  it('shows < 2h warning and 422 cancellation-too-late on reschedule without changing the old appointment', async () => {
    const user = userEvent.setup();
    vi.setSystemTime(oneHourBefore('a-001'));
    renderApp('/appointments', 'patient');

    const rescheduleButtons = await screen.findAllByRole('button', { name: 'Đổi lịch' });
    await user.click(rescheduleButtons[0]!);
    const dialog = await screen.findByRole('dialog', { name: 'Đổi lịch hẹn' });
    expect(within(dialog).getByText('Sắp đến giờ khám (còn dưới 2 giờ)')).toBeInTheDocument();

    const options = await within(dialog).findAllByRole('option');
    await user.click(options[0]!);
    await user.click(within(dialog).getByRole('button', { name: 'Xác nhận đổi lịch' }));

    expect(await within(dialog).findByText('Chỉ hủy được trước giờ khám ít nhất 2 giờ.')).toBeInTheDocument();
    expect(
      within(dialog).getByText(
        'Không thể tự đổi lịch khi còn dưới 2 giờ trước giờ khám. Lịch hẹn cũ vẫn được giữ nguyên.',
      ),
    ).toBeInTheDocument();
    expect(mockDb().appointments.find((a) => a.id === 'a-001')?.status).toBe('booked');
  });

  it('keeps old appointment booked on 409 slot-unavailable and offers suggested slots', async () => {
    const user = userEvent.setup();
    const keys: string[] = [];
    server.use(
      http.post('/fhir/Appointment/:id/$reschedule', async ({ request }) => {
        keys.push(request.headers.get('Idempotency-Key') ?? '');
        return undefined;
      }),
    );

    renderApp('/appointments', 'patient');

    const rescheduleButtons = await screen.findAllByRole('button', { name: 'Đổi lịch' });
    await user.click(rescheduleButtons[0]!);
    const dialog = await screen.findByRole('dialog', { name: 'Đổi lịch hẹn' });
    const options = await within(dialog).findAllByRole('option');
    await user.click(options[0]!);

    // Someone else takes that slot on 06/11 before the patient confirms.
    const freeOnDay = mockDb().slots.filter(
      (s) => s.schedule.reference === 'Schedule/sch-pr-001' && s.status === 'free' && s.start.startsWith('2026-11-06'),
    );
    expect(freeOnDay.length).toBeGreaterThan(1);
    freeOnDay[0]!.status = 'busy';

    await user.click(within(dialog).getByRole('button', { name: 'Xác nhận đổi lịch' }));

    expect(await within(dialog).findByText('Giờ khám này không còn trống.')).toBeInTheDocument();
    expect(
      await within(dialog).findByText(
        'Giờ khám mới vừa có người đặt. Lịch hẹn cũ vẫn được giữ nguyên; hãy chọn giờ trống khác:',
      ),
    ).toBeInTheDocument();
    expect(mockDb().appointments.find((a) => a.id === 'a-001')?.status).toBe('booked');

    const suggestionBtns = await within(dialog).findAllByRole('button', {
      name: /\d{2}:\d{2} · \d{2}\/\d{2}\/\d{4}/,
    });
    await user.click(suggestionBtns[0]!);
    await user.click(within(dialog).getByRole('button', { name: 'Xác nhận đổi lịch' }));

    expect(await screen.findByText('Đã đổi lịch hẹn')).toBeInTheDocument();
    expect(keys).toHaveLength(2);
    expect(keys[1]).not.toBe(keys[0]);
  });
});
