import type { Appointment } from '@medplum/fhirtypes';
import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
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

  /** Another actor moves the appointment while a dialog is open, so the displayed version is stale. */
  function changeElsewhere(changes: Partial<Appointment> = {}, id = 'a-001'): void {
    const appt = mockDb().appointments.find((a) => a.id === id)!;
    Object.assign(appt, changes, { meta: { versionId: '2' } });
  }

  function recordIfMatch(operation: '$cancel' | '$reschedule'): (string | null)[] {
    const seen: (string | null)[] = [];
    server.use(
      http.post(`/fhir/Appointment/:id/${operation}`, ({ request }) => {
        seen.push(request.headers.get('If-Match'));
        return undefined;
      }),
    );
    return seen;
  }

  const CONFIRM_AGAIN = /Lịch hẹn vừa được thay đổi\. Hãy kiểm tra thông tin mới nhất rồi xác nhận lại/;

  it('asks to confirm the cancellation again against the refreshed appointment after a 412', async () => {
    const user = userEvent.setup();
    const ifMatch = recordIfMatch('$cancel');
    renderApp('/appointments', 'patient');

    await user.click(await screen.findByRole('button', { name: 'Hủy lịch' }));
    const dialog = await screen.findByRole('dialog', { name: 'Hủy lịch hẹn' });
    changeElsewhere();
    await user.click(within(dialog).getByRole('button', { name: 'Hủy lịch' }));

    expect(await within(dialog).findByText(CONFIRM_AGAIN)).toBeInTheDocument();
    expect(ifMatch).toEqual(['W/"1"']);
    expect(mockDb().appointments.find((a) => a.id === 'a-001')?.status).toBe('booked');

    await user.click(within(dialog).getByRole('button', { name: 'Hủy lịch' }));

    expect(await screen.findByText('Đã hủy lịch hẹn')).toBeInTheDocument();
    expect(ifMatch).toEqual(['W/"1"', 'W/"2"']);
  });

  it('asks to confirm the reschedule again against the refreshed appointment after a 412', async () => {
    const user = userEvent.setup();
    const ifMatch = recordIfMatch('$reschedule');
    renderApp('/appointments', 'patient');

    await user.click((await screen.findAllByRole('button', { name: 'Đổi lịch' }))[0]!);
    const dialog = await screen.findByRole('dialog', { name: 'Đổi lịch hẹn' });
    await user.click((await within(dialog).findAllByRole('option'))[0]!);
    changeElsewhere({ comment: 'Updated synthetic note' });
    await user.click(within(dialog).getByRole('button', { name: 'Xác nhận đổi lịch' }));

    expect(await within(dialog).findByText(CONFIRM_AGAIN)).toBeInTheDocument();
    expect(within(dialog).getByRole('textbox', { name: 'Lý do khám (không bắt buộc)' })).toHaveValue(
      'Updated synthetic note',
    );
    expect(ifMatch).toEqual(['W/"1"']);

    await user.click(within(dialog).getByRole('button', { name: 'Xác nhận đổi lịch' }));

    expect(await screen.findByText('Đã đổi lịch hẹn')).toBeInTheDocument();
    expect(ifMatch).toEqual(['W/"1"', 'W/"2"']);
  });

  const REFRESH_FAILED = /Chưa tải được thông tin mới nhất của lịch hẹn/;

  /** Makes the S12 read fail until the returned switch is turned off. */
  function failAppointmentRead(): { failing: boolean } {
    const read = { failing: true };
    server.use(
      http.get('/fhir/Appointment/:id', () => (read.failing ? new HttpResponse(null, { status: 503 }) : undefined)),
    );
    return read;
  }

  it('keeps the cancellation disabled until the re-read after a 412 succeeds', async () => {
    const user = userEvent.setup();
    const ifMatch = recordIfMatch('$cancel');
    const read = failAppointmentRead();
    renderApp('/appointments', 'patient');

    await user.click(await screen.findByRole('button', { name: 'Hủy lịch' }));
    const dialog = await screen.findByRole('dialog', { name: 'Hủy lịch hẹn' });
    changeElsewhere();
    const confirm = within(dialog).getByRole('button', { name: 'Hủy lịch' });
    await user.click(confirm);

    expect(await within(dialog).findByText(REFRESH_FAILED)).toBeInTheDocument();
    expect(confirm).toBeDisabled();

    await user.click(within(dialog).getByRole('button', { name: 'Thử lại' }));
    await waitFor(() => expect(within(dialog).getByRole('button', { name: 'Thử lại' })).toBeEnabled());
    expect(confirm).toBeDisabled();

    read.failing = false;
    await user.click(within(dialog).getByRole('button', { name: 'Thử lại' }));

    expect(await within(dialog).findByText(CONFIRM_AGAIN)).toBeInTheDocument();
    expect(within(dialog).queryByText(REFRESH_FAILED)).not.toBeInTheDocument();
    expect(ifMatch).toEqual(['W/"1"']);

    await user.click(confirm);

    expect(await screen.findByText('Đã hủy lịch hẹn')).toBeInTheDocument();
    expect(ifMatch).toEqual(['W/"1"', 'W/"2"']);
  });

  it('keeps the reschedule disabled after a failed re-read, even when the selection changes', async () => {
    const user = userEvent.setup();
    const ifMatch = recordIfMatch('$reschedule');
    const read = failAppointmentRead();
    renderApp('/appointments', 'patient');

    await user.click((await screen.findAllByRole('button', { name: 'Đổi lịch' }))[0]!);
    const dialog = await screen.findByRole('dialog', { name: 'Đổi lịch hẹn' });
    await user.click((await within(dialog).findAllByRole('option'))[0]!);
    changeElsewhere();
    const confirm = within(dialog).getByRole('button', { name: 'Xác nhận đổi lịch' });
    await user.click(confirm);

    expect(await within(dialog).findByText(REFRESH_FAILED)).toBeInTheDocument();
    expect(confirm).toBeDisabled();

    // Another selection clears the 412 message, but the displayed version is still the stale one.
    await user.click((await within(dialog).findAllByRole('option'))[1]!);
    expect(confirm).toBeDisabled();

    read.failing = false;
    await user.click(within(dialog).getByRole('button', { name: 'Thử lại' }));

    await waitFor(() => expect(confirm).toBeEnabled());
    expect(within(dialog).queryByText(REFRESH_FAILED)).not.toBeInTheDocument();
    await user.click(confirm);

    expect(await screen.findByText('Đã đổi lịch hẹn')).toBeInTheDocument();
    expect(ifMatch).toEqual(['W/"1"', 'W/"2"']);
  });

  it('blocks a new confirmation when the appointment refreshed after a 412 is no longer booked', async () => {
    const user = userEvent.setup();
    renderApp('/appointments', 'patient');

    await user.click(await screen.findByRole('button', { name: 'Hủy lịch' }));
    const dialog = await screen.findByRole('dialog', { name: 'Hủy lịch hẹn' });
    changeElsewhere({ status: 'cancelled' });
    await user.click(within(dialog).getByRole('button', { name: 'Hủy lịch' }));

    expect(await within(dialog).findByText('Lịch hẹn này không còn hủy hoặc đổi lịch được nữa.')).toBeInTheDocument();
    expect(within(dialog).getByRole('button', { name: 'Hủy lịch' })).toBeDisabled();
  });

  it('reschedules an appointment in the server shape (specialty and comment) and keeps the note', async () => {
    const user = userEvent.setup();
    const appt = mockDb().appointments.find((a) => a.id === 'a-001')!;
    appt.specialty = appt.serviceType;
    appt.comment = 'Synthetic server note';
    delete appt.serviceType;
    delete appt.description;
    let body: unknown;
    server.use(
      http.post('/fhir/Appointment/:id/$reschedule', async ({ request }) => {
        body = await request.clone().json();
        return undefined;
      }),
    );
    renderApp('/appointments', 'patient');

    expect(await screen.findByText('Synthetic server note')).toBeInTheDocument();
    await user.click((await screen.findAllByRole('button', { name: 'Đổi lịch' }))[0]!);
    const dialog = await screen.findByRole('dialog', { name: 'Đổi lịch hẹn' });
    await user.click((await within(dialog).findAllByRole('option'))[0]!);
    await user.click(within(dialog).getByRole('button', { name: 'Xác nhận đổi lịch' }));

    expect(await screen.findByText('Đã đổi lịch hẹn')).toBeInTheDocument();
    expect(body).toEqual({
      slot: { reference: expect.stringMatching(/^Slot\//) },
      comment: 'Synthetic server note',
    });
  });

  it('offers a 409 suggestion from the S15 response itself and selects its slot', async () => {
    const user = userEvent.setup();
    const slotId = '0192f8a4-0000-7000-8000-000000000001';
    const sent: string[] = [];
    server.use(
      http.post('/fhir/Appointment/:id/$reschedule', async ({ request }) => {
        sent.push(((await request.json()) as { slot: { reference: string } }).slot.reference);
        return HttpResponse.json(
          {
            resourceType: 'OperationOutcome',
            extension: [
              {
                url: 'https://shp.example.org/fhir/StructureDefinition/suggested-slots',
                extension: [
                  {
                    url: 'slot',
                    extension: [
                      { url: 'reference', valueReference: { reference: `Slot/${slotId}` } },
                      { url: 'practitioner', valueReference: { reference: 'Practitioner/pr-001' } },
                      { url: 'start', valueInstant: '2026-11-09T02:00:00Z' },
                      { url: 'end', valueInstant: '2026-11-09T02:30:00Z' },
                    ],
                  },
                ],
              },
            ],
            issue: [{ severity: 'error', code: 'conflict', details: { coding: [{ code: 'slot-unavailable' }] } }],
          },
          { status: 409 },
        );
      }),
    );
    renderApp('/appointments', 'patient');

    await user.click((await screen.findAllByRole('button', { name: 'Đổi lịch' }))[0]!);
    const dialog = await screen.findByRole('dialog', { name: 'Đổi lịch hẹn' });
    await user.click((await within(dialog).findAllByRole('option'))[0]!);
    await user.click(within(dialog).getByRole('button', { name: 'Xác nhận đổi lịch' }));
    await user.click(await within(dialog).findByRole('button', { name: /09\/11\/2026/ }));
    await user.click(within(dialog).getByRole('button', { name: 'Xác nhận đổi lịch' }));

    await waitFor(() => expect(sent).toHaveLength(2));
    expect(sent[1]).toBe(`Slot/${slotId}`);
  });

  it('keeps the cancellation guarded after closing and reopening the dialog while the re-read still fails', async () => {
    const user = userEvent.setup();
    const ifMatch = recordIfMatch('$cancel');
    const read = failAppointmentRead();
    renderApp('/appointments', 'patient');

    await user.click(await screen.findByRole('button', { name: 'Hủy lịch' }));
    let dialog = await screen.findByRole('dialog', { name: 'Hủy lịch hẹn' });
    changeElsewhere();
    await user.click(within(dialog).getByRole('button', { name: 'Hủy lịch' }));
    expect(await within(dialog).findByText(REFRESH_FAILED)).toBeInTheDocument();

    await user.click(within(dialog).getByRole('button', { name: 'Đóng' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

    await user.click(await screen.findByRole('button', { name: 'Hủy lịch' }));
    dialog = await screen.findByRole('dialog', { name: 'Hủy lịch hẹn' });
    expect(await within(dialog).findByText(REFRESH_FAILED)).toBeInTheDocument();
    expect(within(dialog).getByRole('button', { name: 'Hủy lịch' })).toBeDisabled();

    read.failing = false;
    await user.click(within(dialog).getByRole('button', { name: 'Thử lại' }));
    await waitFor(() => expect(within(dialog).queryByText(REFRESH_FAILED)).not.toBeInTheDocument());
    await user.click(within(dialog).getByRole('button', { name: 'Hủy lịch' }));

    expect(await screen.findByText('Đã hủy lịch hẹn')).toBeInTheDocument();
    expect(ifMatch).toEqual(['W/"1"', 'W/"2"']);
  });

  it('keeps the reschedule guarded after closing and reopening the dialog while the re-read still fails', async () => {
    const user = userEvent.setup();
    const ifMatch = recordIfMatch('$reschedule');
    const read = failAppointmentRead();
    renderApp('/appointments', 'patient');

    await user.click((await screen.findAllByRole('button', { name: 'Đổi lịch' }))[0]!);
    let dialog = await screen.findByRole('dialog', { name: 'Đổi lịch hẹn' });
    await user.click((await within(dialog).findAllByRole('option'))[0]!);
    changeElsewhere();
    await user.click(within(dialog).getByRole('button', { name: 'Xác nhận đổi lịch' }));
    expect(await within(dialog).findByText(REFRESH_FAILED)).toBeInTheDocument();

    await user.click(within(dialog).getByRole('button', { name: 'Đóng' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

    await user.click((await screen.findAllByRole('button', { name: 'Đổi lịch' }))[0]!);
    dialog = await screen.findByRole('dialog', { name: 'Đổi lịch hẹn' });
    const confirm = within(dialog).getByRole('button', { name: 'Xác nhận đổi lịch' });
    await user.click((await within(dialog).findAllByRole('option'))[0]!);
    expect(await within(dialog).findByText(REFRESH_FAILED)).toBeInTheDocument();
    expect(confirm).toBeDisabled();

    read.failing = false;
    await user.click(within(dialog).getByRole('button', { name: 'Thử lại' }));
    await waitFor(() => expect(confirm).toBeEnabled());
    await user.click(confirm);

    expect(await screen.findByText('Đã đổi lịch hẹn')).toBeInTheDocument();
    expect(ifMatch).toEqual(['W/"1"', 'W/"2"']);
  });

  it('keeps the first appointment guarded when a second appointment also gets a 412', async () => {
    const user = userEvent.setup();
    const existing = mockDb().appointments.find((a) => a.id === 'a-001')!;
    existing.comment = 'Synthetic first visit';
    mockDb().appointments.push({ ...existing, id: 'a-extra-1', comment: 'Synthetic second visit' });
    const ifMatch = recordIfMatch('$reschedule');
    failAppointmentRead();
    renderApp('/appointments', 'patient');

    const rowOf = async (comment: string): Promise<HTMLElement> =>
      (await screen.findByText(comment)).closest('tr') as HTMLElement;

    // First appointment: 412 and a failed re-read, then the dialog is closed.
    let row = await rowOf('Synthetic first visit');
    await user.click(within(row).getByRole('button', { name: 'Đổi lịch' }));
    let dialog = await screen.findByRole('dialog', { name: 'Đổi lịch hẹn' });
    await user.click((await within(dialog).findAllByRole('option'))[0]!);
    changeElsewhere();
    await user.click(within(dialog).getByRole('button', { name: 'Xác nhận đổi lịch' }));
    expect(await within(dialog).findByText(REFRESH_FAILED)).toBeInTheDocument();
    await user.click(within(dialog).getByRole('button', { name: 'Đóng' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

    // Second appointment: its own 412 and failed re-read must not replace the first guard.
    row = await rowOf('Synthetic second visit');
    await user.click(within(row).getByRole('button', { name: 'Đổi lịch' }));
    dialog = await screen.findByRole('dialog', { name: 'Đổi lịch hẹn' });
    await user.click((await within(dialog).findAllByRole('option'))[0]!);
    changeElsewhere({}, 'a-extra-1');
    await user.click(within(dialog).getByRole('button', { name: 'Xác nhận đổi lịch' }));
    expect(await within(dialog).findByText(REFRESH_FAILED)).toBeInTheDocument();
    await user.click(within(dialog).getByRole('button', { name: 'Đóng' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

    // Reopen the first appointment: it must still refuse to confirm the version it already sent.
    row = await rowOf('Synthetic first visit');
    await user.click(within(row).getByRole('button', { name: 'Đổi lịch' }));
    dialog = await screen.findByRole('dialog', { name: 'Đổi lịch hẹn' });
    const confirm = within(dialog).getByRole('button', { name: 'Xác nhận đổi lịch' });
    await user.click((await within(dialog).findAllByRole('option'))[0]!);
    expect(await within(dialog).findByText(REFRESH_FAILED)).toBeInTheDocument();
    expect(confirm).toBeDisabled();
    expect(ifMatch).toEqual(['W/"1"', 'W/"1"']);
  });

  const REFRESHING = /Đang tải thông tin mới nhất của lịch hẹn/;

  const ACTIONS = {
    cancel: { operation: '$cancel', open: 'Hủy lịch', title: 'Hủy lịch hẹn', confirm: 'Hủy lịch' },
    reschedule: { operation: '$reschedule', open: 'Đổi lịch', title: 'Đổi lịch hẹn', confirm: 'Xác nhận đổi lịch' },
  } as const;

  type Action = keyof typeof ACTIONS;
  type User = ReturnType<typeof userEvent.setup>;

  /** Opens the dialog of the first appointment; for a reschedule it also picks a slot, so only the guard can block. */
  async function openAction(user: User, action: Action): Promise<{ dialog: HTMLElement; confirm: HTMLElement }> {
    await user.click((await screen.findAllByRole('button', { name: ACTIONS[action].open }))[0]!);
    const dialog = await screen.findByRole('dialog', { name: ACTIONS[action].title });
    if (action === 'reschedule') await user.click((await within(dialog).findAllByRole('option'))[0]!);
    return { dialog, confirm: within(dialog).getByRole('button', { name: ACTIONS[action].confirm }) };
  }

  /** Escape also works while the Close button is disabled by a pending confirmation. */
  async function closeDialog(user: User): Promise<void> {
    await user.keyboard('{Escape}');
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
  }

  it.each([
    ['cancel', 'reschedule'],
    ['reschedule', 'cancel'],
  ] as const)('keeps the guard when switching from %s to %s after a failed re-read', async (first, second) => {
    const user = userEvent.setup();
    const firstIfMatch = recordIfMatch(ACTIONS[first].operation);
    const secondIfMatch = recordIfMatch(ACTIONS[second].operation);
    const read = failAppointmentRead();
    renderApp('/appointments', 'patient');

    const opened = await openAction(user, first);
    changeElsewhere();
    await user.click(opened.confirm);
    expect(await within(opened.dialog).findByText(REFRESH_FAILED)).toBeInTheDocument();
    await closeDialog(user);

    const other = await openAction(user, second);
    expect(await within(other.dialog).findByText(REFRESH_FAILED)).toBeInTheDocument();
    expect(other.confirm).toBeDisabled();

    read.failing = false;
    await user.click(within(other.dialog).getByRole('button', { name: 'Thử lại' }));
    await waitFor(() => expect(other.confirm).toBeEnabled());
    await user.click(other.confirm);

    await waitFor(() => expect(secondIfMatch).toEqual(['W/"2"']));
    expect(firstIfMatch).toEqual(['W/"1"']);
  });

  it.each(['cancel', 'reschedule'] as const)(
    'uses the re-read version when the %s dialog was closed before S12 succeeded and the list is stale',
    async (action) => {
      const user = userEvent.setup();
      const ifMatch = recordIfMatch(ACTIONS[action].operation);
      let release = (): void => {};
      const held = new Promise<void>((resolve) => {
        release = resolve;
      });
      server.use(
        http.get('/fhir/Appointment/:id', async () => {
          await held;
          return undefined;
        }),
      );
      renderApp('/appointments', 'patient');

      const opened = await openAction(user, action);
      changeElsewhere({ comment: 'Updated synthetic note' });
      // The list cannot be refreshed any more, so it keeps showing the rejected version.
      server.use(http.get('/fhir/Appointment', () => new HttpResponse(null, { status: 503 })));
      await user.click(opened.confirm);

      expect(await within(opened.dialog).findByText(REFRESHING)).toBeInTheDocument();
      expect(within(opened.dialog).queryByText(REFRESH_FAILED)).not.toBeInTheDocument();
      await closeDialog(user);
      expect(screen.queryByText('Updated synthetic note')).not.toBeInTheDocument();

      release();
      expect(await screen.findByText('Updated synthetic note')).toBeInTheDocument();

      const reopened = await openAction(user, action);
      await waitFor(() => expect(reopened.confirm).toBeEnabled());
      await user.click(reopened.confirm);

      await waitFor(() => expect(ifMatch).toEqual(['W/"1"', 'W/"2"']));
    },
  );

  const SEEDED_NOTE = 'Đau ngực khi gắng sức';

  /** Opens the detail dialog from the row showing this note, on whichever tab is selected. */
  async function openDetail(user: User, note: string): Promise<HTMLElement> {
    const row = (await screen.findByText(note)).closest('tr') as HTMLElement;
    await user.click(within(row).getByRole('button', { name: 'Xem' }));
    return screen.findByRole('dialog', { name: 'Chi tiết lịch hẹn' });
  }

  /** Reads the detail once, so S12 is cached, then closes the dialog. */
  async function cacheDetail(user: User): Promise<void> {
    const detail = await openDetail(user, SEEDED_NOTE);
    expect(await within(detail).findByText(SEEDED_NOTE)).toBeInTheDocument();
    await closeDialog(user);
  }

  /** Holds the following S12 reads, so only a cached copy could fill the detail dialog until `release`. */
  function holdAppointmentRead(): () => void {
    let release = (): void => {};
    const held = new Promise<void>((resolve) => {
      release = resolve;
    });
    server.use(
      http.get('/fhir/Appointment/:id', async () => {
        await held;
        return undefined;
      }),
    );
    return () => release();
  }

  it.each(['cancel', 'reschedule'] as const)(
    'shows the new state when the detail dialog is reopened after a %s',
    async (action) => {
      const user = userEvent.setup();
      renderApp('/appointments', 'patient');
      await cacheDetail(user);

      const opened = await openAction(user, action);
      await user.click(opened.confirm);
      await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
      const release = holdAppointmentRead();

      await user.click(screen.getByRole('tab', { name: /^Đã qua/ }));
      const detail = await openDetail(user, SEEDED_NOTE);
      expect(within(detail).queryByText(SEEDED_NOTE)).not.toBeInTheDocument();

      release();
      expect(await within(detail).findByText('Lý do hủy')).toBeInTheDocument();
    },
  );

  it.each(['cancel', 'reschedule'] as const)(
    'shows the new note when the detail dialog is reopened after a 412 on %s',
    async (action) => {
      const user = userEvent.setup();
      renderApp('/appointments', 'patient');
      await cacheDetail(user);

      const opened = await openAction(user, action);
      changeElsewhere({ comment: 'Updated synthetic note', description: 'Updated synthetic note' });
      await user.click(opened.confirm);
      expect(await within(opened.dialog).findByText(CONFIRM_AGAIN)).toBeInTheDocument();
      await closeDialog(user);
      const release = holdAppointmentRead();

      const detail = await openDetail(user, 'Updated synthetic note');
      expect(within(detail).queryByText(SEEDED_NOTE)).not.toBeInTheDocument();

      release();
      expect(await within(detail).findByText('Updated synthetic note')).toBeInTheDocument();
    },
  );

  it('displays appointments booked on behalf of linked children and relatives without leaking raw traceId in UI alerts', async () => {
    const user = userEvent.setup();
    const base = mockDb().appointments.find((a) => a.id === 'a-001')!;
    mockDb().appointments.push({
      ...base,
      id: 'a-child-001',
      description: 'Khám hô hấp trẻ em',
      participant: [
        { actor: { reference: 'Patient/p-003', display: 'Lê Hoàng Yến' }, status: 'accepted' },
        { actor: { reference: 'Practitioner/pr-005', display: 'BS. Hoàng Gia Bảo' }, status: 'accepted' },
      ],
    });

    renderApp('/appointments', 'patient');

    expect(await screen.findByText('Lịch hẹn đặt hộ người thân & trẻ em')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Xem tất cả lịch hẹn gia đình' }));

    expect(await screen.findByText('Khám hô hấp trẻ em')).toBeInTheDocument();
    expect(screen.getAllByText('Lê Hoàng Yến').length).toBeGreaterThan(0);
    expect(screen.queryByText(/Mã truy vết:/)).not.toBeInTheDocument();
  });

  it('shows a loading state while practitioner names load and neutral text when unknown, never BS #id', async () => {
    const user = userEvent.setup();
    const appt = mockDb().appointments.find((a) => a.id === 'a-001')!;
    appt.participant = [
      { actor: { reference: 'Patient/p-001' }, status: 'accepted' },
      { actor: { reference: 'Practitioner/00000000-0000-0000-0000-000000000001' }, status: 'accepted' },
    ];
    let releasePractitioners!: () => void;
    const gate = new Promise<void>((resolve) => {
      releasePractitioners = resolve;
    });
    server.use(
      http.get('/fhir/Practitioner', async () => {
        await gate;
        return HttpResponse.json({
          resourceType: 'Bundle',
          type: 'searchset',
          entry: [],
        });
      }),
    );

    renderApp('/appointments', 'patient');

    // While practitioner directory is still loading, show loading state and never "BS #000001".
    expect(await screen.findByText('Đang tải tên bác sĩ…')).toBeInTheDocument();
    expect(screen.queryByText(/BS #/)).not.toBeInTheDocument();

    // After practitioner directory resolves without that practitioner, show neutral unknown text.
    releasePractitioners();
    expect(await screen.findByText('Chưa cập nhật bác sĩ')).toBeInTheDocument();
    expect(screen.queryByText(/BS #/)).not.toBeInTheDocument();

    // Detail dialog also shows neutral text rather than "BS #000001".
    await user.click(screen.getByRole('button', { name: 'Xem' }));
    const dialog = await screen.findByRole('dialog', { name: 'Chi tiết lịch hẹn' });
    expect(await within(dialog).findByText('Chưa cập nhật bác sĩ')).toBeInTheDocument();
    expect(within(dialog).queryByText(/BS #/)).not.toBeInTheDocument();
  });
});
