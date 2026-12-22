import type { Parameters, Patient } from '@medplum/fhirtypes';
import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { HttpResponse, http } from 'msw';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import * as clinical from '@/api/clinical';
import * as scheduling from '@/api/scheduling';
import {
  CCCD_CONSENT_URL,
  CCCD_REASON_URL,
  CCCD_SYSTEM,
  checkCccdMismatch,
  decodeCccd,
  maskCccd,
} from '@/api/nationalId';
import { mockDb, resetMockDb } from '@/mocks/handlers';
import { server } from '@/mocks/server';
import { renderApp } from '@/test/render';

// Wednesday 04/11/2026 09:00 local system time: matches queue appointments in createDb().
beforeEach(() => {
  vi.useFakeTimers({ toFake: ['Date'] });
  vi.setSystemTime(new Date(2026, 10, 4, 9, 0, 0));
  resetMockDb();
});
afterEach(() => {
  vi.restoreAllMocks();
  vi.useRealTimers();
});

describe('nationalId helpers (WEB-28)', () => {
  it('decodes gender/century and birth year and detects mismatches', () => {
    expect(decodeCccd('000085012345')).toEqual({ gender: 'male', birthYear: 1985 });
    expect(decodeCccd('000194012345')).toEqual({ gender: 'female', birthYear: 1994 });
    expect(decodeCccd('000205012345')).toEqual({ gender: 'male', birthYear: 2005 });
    expect(decodeCccd('000308012345')).toEqual({ gender: 'female', birthYear: 2008 });
    expect(decodeCccd('123')).toBeUndefined();
    expect(maskCccd('000194012345')).toBe('********2345');

    const patient: Patient = { resourceType: 'Patient', id: 'p-test', gender: 'female', birthDate: '1994-06-18' };
    expect(checkCccdMismatch('000194012345', patient)?.hasMismatch).toBe(false);
    expect(checkCccdMismatch('000094012345', patient)).toMatchObject({
      hasMismatch: true,
      genderMismatch: true,
      birthYearMismatch: false,
    });
    expect(checkCccdMismatch('000188012345', patient)).toMatchObject({
      hasMismatch: true,
      genderMismatch: false,
      birthYearMismatch: true,
    });
  });
});

describe('QueuePage CCCD supplement & reveal (WEB-28)', () => {
  it('does not reopen the same patient after check-in completes while their dialog is open', async () => {
    const user = userEvent.setup();
    let release!: () => void;
    const pending = new Promise<void>((resolve) => {
      release = resolve;
    });
    const original = scheduling.checkIn;
    vi.spyOn(scheduling, 'checkIn').mockImplementation(async (appointment) => {
      await pending;
      return original(appointment);
    });
    renderApp('/queue', 'nurse');
    const row = (await screen.findByText('Hoàng Thị Mai')).closest('tr')!;
    await user.click(within(row as HTMLElement).getByRole('button', { name: 'Check-in' }));
    await user.click(within(row as HTMLElement).getByRole('button', { name: 'CCCD' }));
    const dialog = await screen.findByRole('dialog');
    await user.type(await within(dialog).findByLabelText('Số CCCD (12 chữ số)'), '000194012345');
    await user.click(within(dialog).getByRole('checkbox', { name: /Bệnh nhân đã đồng ý/ }));
    release();
    await screen.findByText('Đã check-in Hoàng Thị Mai');
    await user.click(within(dialog).getByRole('button', { name: 'Đóng' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
  });

  it('defers a completed check-in until the current patient dialog closes', async () => {
    const user = userEvent.setup();
    let release!: () => void;
    const pending = new Promise<void>((resolve) => {
      release = resolve;
    });
    const original = scheduling.checkIn;
    vi.spyOn(scheduling, 'checkIn').mockImplementation(async (appointment) => {
      await pending;
      return original(appointment);
    });
    renderApp('/queue', 'nurse');
    const first = (await screen.findByText('Hoàng Thị Mai')).closest('tr')!;
    const second = (await screen.findByText('Vũ Minh Khang')).closest('tr')!;
    await user.click(within(first as HTMLElement).getByRole('button', { name: 'Check-in' }));
    await user.click(within(second as HTMLElement).getByRole('button', { name: 'CCCD' }));
    const dialog = await screen.findByRole('dialog');
    const input = await within(dialog).findByLabelText('Số CCCD (12 chữ số)');
    await user.type(input, '000194012345');
    await user.click(within(dialog).getByRole('checkbox', { name: /Bệnh nhân đã đồng ý/ }));
    release();
    await screen.findByText('Đã check-in Hoàng Thị Mai');
    expect(within(dialog).getByText('Vũ Minh Khang')).toBeInTheDocument();
    expect(input).toHaveValue('000194012345');
    await user.click(within(dialog).getByRole('button', { name: 'Đóng' }));
    const next = await screen.findByRole('dialog');
    expect(await within(next).findByText('Hoàng Thị Mai')).toBeInTheDocument();
    expect(await within(next).findByLabelText('Số CCCD (12 chữ số)')).toHaveValue('');
    expect(within(next).getByRole('checkbox', { name: /Bệnh nhân đã đồng ý/ })).not.toBeChecked();
  });

  it('ignores a reveal response after confirmation is cancelled', async () => {
    const user = userEvent.setup();
    let release!: (value: string) => void;
    const pending = new Promise<string>((resolve) => {
      release = resolve;
    });
    const reveal = vi.spyOn(clinical, 'revealPatientNationalId').mockReturnValue(pending);
    renderApp('/queue', 'nurse');
    const row = (await screen.findByText('Hoàng Thị Mai')).closest('tr')!;
    await user.click(within(row as HTMLElement).getByRole('button', { name: 'CCCD' }));
    const dialog = await screen.findByRole('dialog');
    await user.type(await within(dialog).findByLabelText('Số CCCD (12 chữ số)'), '000194012345');
    await user.click(within(dialog).getByRole('checkbox', { name: /Bệnh nhân đã đồng ý/ }));
    await user.click(within(dialog).getByRole('button', { name: 'Lưu CCCD' }));
    await within(dialog).findByText('********2345');
    await user.click(within(dialog).getByRole('button', { name: 'Hiện số đầy đủ' }));
    await user.click(within(dialog).getByRole('button', { name: 'Xác nhận xem' }));
    expect(reveal).toHaveBeenCalledOnce();
    await user.click(within(dialog).getByRole('button', { name: 'Hủy' }));
    release('000194012345');
    await waitFor(() => expect(within(dialog).getByRole('button', { name: 'Hiện số đầy đủ' })).toBeEnabled());
    expect(within(dialog).queryByText('000194012345')).not.toBeInTheDocument();
    expect(within(dialog).getByText('********2345')).toBeInTheDocument();
  });

  it('opens CCCD supplement modal after check-in and allows skipping without saving', async () => {
    const user = userEvent.setup();
    let putCalls = 0;
    server.use(
      http.put('/fhir/Patient/:id', () => {
        putCalls++;
        return undefined;
      }),
    );

    renderApp('/queue', 'nurse');
    const row = (await screen.findByText('Hoàng Thị Mai')).closest('tr')!;
    await user.click(within(row as HTMLElement).getByRole('button', { name: 'Check-in' }));

    expect(await screen.findByText('Đã check-in Hoàng Thị Mai')).toBeInTheDocument();
    const dialog = await screen.findByRole('dialog', { name: 'Bổ sung số CCCD' });
    expect(within(dialog).getByText(/Bệnh nhân đã được check-in/)).toBeInTheDocument();

    await user.click(within(dialog).getByRole('button', { name: 'Bỏ qua' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
    expect(putCalls).toBe(0);
  });

  it('requires consent, saves CCCD masked, and reveals full number only after confirmation', async () => {
    const user = userEvent.setup();
    let sentBody: Patient | undefined;
    let sentIfMatch: string | null = null;
    server.use(
      http.put('/fhir/Patient/:id', async ({ request }) => {
        sentIfMatch = request.headers.get('If-Match');
        sentBody = (await request.clone().json()) as Patient;
        return undefined;
      }),
    );

    renderApp('/queue', 'nurse');
    const row = (await screen.findByText('Hoàng Thị Mai')).closest('tr')!;
    await user.click(within(row as HTMLElement).getByRole('button', { name: 'CCCD' }));

    const dialog = await screen.findByRole('dialog', { name: 'Bổ sung số CCCD' });
    // p-005 (Hoàng Thị Mai) is female, 1994 -> 000194012345 matches without mismatch
    await user.type(await within(dialog).findByLabelText('Số CCCD (12 chữ số)'), '000194012345');

    // Submitting without consent is blocked
    await user.click(within(dialog).getByRole('button', { name: 'Lưu CCCD' }));
    expect(await within(dialog).findByText('Cần xác nhận sự đồng ý của bệnh nhân trước khi lưu.')).toBeInTheDocument();

    await user.click(within(dialog).getByRole('checkbox', { name: /Bệnh nhân đã đồng ý/ }));
    await user.click(within(dialog).getByRole('button', { name: 'Lưu CCCD' }));

    expect(await within(dialog).findByText('********2345')).toBeInTheDocument();
    expect(within(dialog).queryByText('000194012345')).not.toBeInTheDocument();
    expect(sentIfMatch).toBe('W/"1"');
    const cccdIdent = sentBody?.identifier?.find((i) => i.system === CCCD_SYSTEM);
    expect(cccdIdent?.value).toBe('000194012345');
    expect(cccdIdent?.extension?.find((e) => e.url === CCCD_CONSENT_URL)?.valueBoolean).toBe(true);

    // Reveal requires confirmation
    await user.click(within(dialog).getByRole('button', { name: 'Hiện số đầy đủ' }));
    expect(await within(dialog).findByText('Xác nhận xem số CCCD đầy đủ')).toBeInTheDocument();
    expect(within(dialog).queryByText('000194012345')).not.toBeInTheDocument();

    await user.click(within(dialog).getByRole('button', { name: 'Xác nhận xem' }));
    expect(await within(dialog).findByText('000194012345')).toBeInTheDocument();

    await user.click(within(dialog).getByRole('button', { name: 'Ẩn số' }));
    expect(within(dialog).queryByText('000194012345')).not.toBeInTheDocument();
    expect(within(dialog).getByText('********2345')).toBeInTheDocument();
  });

  it('warns on gender or birth-year mismatch and requires a reason of 10-200 chars', async () => {
    const user = userEvent.setup();
    let sentBody: Patient | undefined;
    server.use(
      http.put('/fhir/Patient/:id', async ({ request }) => {
        sentBody = (await request.clone().json()) as Patient;
        return undefined;
      }),
    );

    renderApp('/queue', 'nurse');
    const row = (await screen.findByText('Hoàng Thị Mai')).closest('tr')!;
    await user.click(within(row as HTMLElement).getByRole('button', { name: 'CCCD' }));

    const dialog = await screen.findByRole('dialog', { name: 'Bổ sung số CCCD' });
    // 000088012345 = male, 1988 vs p-005 female, 1994
    await user.type(await within(dialog).findByLabelText('Số CCCD (12 chữ số)'), '000088012345');

    expect(
      await within(dialog).findByText('Số CCCD không khớp giới tính hoặc năm sinh trên hồ sơ'),
    ).toBeInTheDocument();
    await user.click(within(dialog).getByRole('checkbox', { name: /Bệnh nhân đã đồng ý/ }));

    // Empty / short reason rejected client-side
    await user.click(within(dialog).getByRole('button', { name: 'Lưu CCCD' }));
    expect(
      await within(dialog).findByText('Vui lòng nhập lý do từ 10 đến 200 ký tự khi có chênh lệch.'),
    ).toBeInTheDocument();

    await user.type(
      within(dialog).getByLabelText('Lý do chênh lệch (10–200 ký tự)'),
      'Đã đối chiếu trực tiếp thẻ CCCD tại quầy tiếp đón',
    );
    await user.click(within(dialog).getByRole('button', { name: 'Lưu CCCD' }));

    expect(await within(dialog).findByText('********2345')).toBeInTheDocument();
    const reasonExt = sentBody?.identifier
      ?.find((i) => i.system === CCCD_SYSTEM)
      ?.extension?.find((e) => e.url === CCCD_REASON_URL);
    expect(reasonExt?.valueString).toBe('Đã đối chiếu trực tiếp thẻ CCCD tại quầy tiếp đón');
  });

  it('shows duplicate notice on 422 duplicate-patient-suspected without saving', async () => {
    const user = userEvent.setup();
    renderApp('/queue', 'nurse');

    // Save 000194012345 for p-005 (Hoàng Thị Mai)
    const row1 = (await screen.findByText('Hoàng Thị Mai')).closest('tr')!;
    await user.click(within(row1 as HTMLElement).getByRole('button', { name: 'CCCD' }));
    const dialog1 = await screen.findByRole('dialog', { name: 'Bổ sung số CCCD' });
    await user.type(await within(dialog1).findByLabelText('Số CCCD (12 chữ số)'), '000194012345');
    await user.click(within(dialog1).getByRole('checkbox', { name: /Bệnh nhân đã đồng ý/ }));
    await user.click(within(dialog1).getByRole('button', { name: 'Lưu CCCD' }));
    expect(await within(dialog1).findByText('********2345')).toBeInTheDocument();
    await user.click(within(dialog1).getByRole('button', { name: 'Đóng' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

    // Try saving the same CCCD for p-006 (Vũ Minh Khang)
    const row2 = (await screen.findByText('Vũ Minh Khang')).closest('tr')!;
    await user.click(within(row2 as HTMLElement).getByRole('button', { name: 'CCCD' }));
    const dialog2 = await screen.findByRole('dialog', { name: 'Bổ sung số CCCD' });
    await user.type(await within(dialog2).findByLabelText('Số CCCD (12 chữ số)'), '000194012345');
    await user.type(
      within(dialog2).getByLabelText('Lý do chênh lệch (10–200 ký tự)'),
      'Kiểm tra trùng thẻ tại quầy tiếp đón',
    );
    await user.click(within(dialog2).getByRole('checkbox', { name: /Bệnh nhân đã đồng ý/ }));
    await user.click(within(dialog2).getByRole('button', { name: 'Lưu CCCD' }));

    expect(
      await within(dialog2).findByText(/Số CCCD này đã thuộc về một hồ sơ bệnh nhân khác nên chưa được lưu/),
    ).toBeInTheDocument();
    const p6 = mockDb().patients.find((p) => p.id === 'p-006');
    expect(p6?.identifier?.some((i) => i.system === CCCD_SYSTEM)).toBe(false);
  });

  it('does not show Check-in or CCCD buttons to a doctor', async () => {
    renderApp('/queue', 'doctor');
    expect(await screen.findByText('Hoàng Thị Mai')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Check-in' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'CCCD' })).not.toBeInTheDocument();
  });
});

describe('Front desk operations (WEB-08)', () => {
  it('restricts book, cancel, reschedule, and check-in actions to nurses', async () => {
    renderApp('/queue', 'doctor');
    expect(await screen.findByText('Hoàng Thị Mai')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Đặt lịch hộ' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Check-in' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Đổi lịch' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Hủy lịch' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'CCCD' })).not.toBeInTheDocument();
  });

  it('shows a clear error when check-in is attempted outside the -60/+30 minute window', async () => {
    const user = userEvent.setup();
    renderApp('/queue', 'nurse');

    // a-q4 (Vũ Minh Khang) is at 10:30 while mock clock is 09:00 (> 60 minutes early).
    const row = (await screen.findByText('Vũ Minh Khang')).closest('tr')!;
    await user.click(within(row as HTMLElement).getByRole('button', { name: 'Check-in' }));

    expect(await screen.findByText('Chưa thể check-in ngoài khung giờ quy định')).toBeInTheDocument();
    expect(
      screen.getByText(/Lịch hẹn của Vũ Minh Khang lúc 10:30 đang nằm ngoài khung giờ check-in/),
    ).toBeInTheDocument();
    expect(mockDb().appointments.find((a) => a.id === 'a-q4')?.status).toBe('booked');
    expect(screen.queryByRole('dialog', { name: 'Bổ sung số CCCD' })).not.toBeInTheDocument();
  });

  it('books an appointment on behalf of a patient with channel=staff and handles slot suggestions', async () => {
    const user = userEvent.setup();
    let seenBody: Parameters | undefined;
    let seenKey: string | null = null;
    server.use(
      http.post('/fhir/Appointment/$book', async ({ request }) => {
        seenKey = request.headers.get('Idempotency-Key');
        seenBody = (await request.clone().json()) as Parameters;
        return undefined;
      }),
    );

    renderApp('/queue', 'nurse');
    await user.click(await screen.findByRole('button', { name: 'Đặt lịch hộ' }));
    const dialog = await screen.findByRole('dialog', { name: 'Đặt lịch khám hộ bệnh nhân' });

    await user.type(within(dialog).getByLabelText('Tìm bệnh nhân'), 'Bình');
    await user.click(within(dialog).getByRole('button', { name: 'Tìm kiếm' }));
    await user.click(await within(dialog).findByRole('button', { name: /Trần Văn Bình/ }));

    await user.click(within(dialog).getByRole('textbox', { name: 'Chuyên khoa' }));
    await user.click(await screen.findByRole('option', { name: 'Tim mạch' }));
    await user.click(within(dialog).getByRole('textbox', { name: 'Bác sĩ' }));
    await user.click(await screen.findByRole('option', { name: 'BS. Lê Minh Quân' }));

    const slots = await within(dialog).findAllByRole('option');
    await user.click(slots[0]!);
    await user.type(within(dialog).getByLabelText('Lý do khám (không bắt buộc)'), 'Đặt hộ tại quầy');
    await user.click(within(dialog).getByRole('button', { name: 'Đặt lịch' }));

    expect(await screen.findByText('Đã đặt lịch hộ cho Trần Văn Bình')).toBeInTheDocument();
    expect(seenKey).toBeTruthy();
    expect(seenBody?.parameter).toEqual(
      expect.arrayContaining([
        expect.objectContaining({ name: 'patient', valueReference: { reference: 'Patient/p-002' } }),
        expect.objectContaining({ name: 'channel', valueCode: 'staff' }),
        expect.objectContaining({ name: 'comment', valueString: 'Đặt hộ tại quầy' }),
      ]),
    );
  });

  it("searches today's free slots from now so started slots are not offered (F2)", async () => {
    const user = userEvent.setup();
    const original = scheduling.searchSlots;
    const seen: string[] = [];
    vi.spyOn(scheduling, 'searchSlots').mockImplementation(async (q) => {
      seen.push(q.from);
      return original(q);
    });
    renderApp('/queue?book=1&date=2026-11-04', 'nurse');
    const dialog = await screen.findByRole('dialog', { name: 'Đặt lịch khám hộ bệnh nhân' });
    await user.click(within(dialog).getByRole('textbox', { name: 'Chuyên khoa' }));
    await user.click(await screen.findByRole('option', { name: 'Tim mạch' }));
    await user.click(within(dialog).getByRole('textbox', { name: 'Bác sĩ' }));
    await user.click(await screen.findByRole('option', { name: 'BS. Lê Minh Quân' }));
    await waitFor(() => expect(seen.length).toBeGreaterThan(0));
    // A bare date would also offer the slots earlier today; an instant excludes them.
    expect(seen[0]).toMatch(/^2026-11-04T\d{2}:\d{2}:\d{2}\.\d{3}Z$/);
  });

  it('cancels an upcoming appointment on behalf of a patient even within 2 hours of start', async () => {
    const user = userEvent.setup();
    let seenIfMatch: string | null = null;
    let seenKey: string | null = null;
    server.use(
      http.post('/fhir/Appointment/:id/$cancel', ({ request }) => {
        seenIfMatch = request.headers.get('If-Match');
        seenKey = request.headers.get('Idempotency-Key');
        return undefined;
      }),
    );

    renderApp('/queue', 'nurse');
    // a-q3 (Hoàng Thị Mai) is at 09:30, 30 minutes from mock 09:00 (<2h: allowed for nurse).
    const row = (await screen.findByText('Hoàng Thị Mai')).closest('tr')!;
    await user.click(within(row as HTMLElement).getByRole('button', { name: 'Hủy lịch' }));

    const dialog = await screen.findByRole('dialog', { name: 'Hủy lịch hẹn' });
    expect(within(dialog).getByText(/Điều dưỡng có thể hủy lịch hẹn hộ bệnh nhân/)).toBeInTheDocument();
    await user.click(within(dialog).getByRole('textbox', { name: 'Lý do hủy' }));
    await user.click(await screen.findByRole('option', { name: 'Bác sĩ không có mặt' }));
    await user.click(within(dialog).getByRole('button', { name: 'Hủy lịch' }));

    expect(await screen.findByText('Đã hủy lịch hẹn của Hoàng Thị Mai')).toBeInTheDocument();
    expect(seenIfMatch).toBe('W/"1"');
    expect(seenKey).toBeTruthy();
    const cancelled = mockDb().appointments.find((a) => a.id === 'a-q3');
    expect(cancelled?.status).toBe('cancelled');
    expect(cancelled?.cancelationReason?.coding?.[0]?.code).toBe('practitioner-unavailable');
  });

  it('reschedules an appointment on behalf of a patient without the patient <2h block', async () => {
    const user = userEvent.setup();
    const beforeCount = mockDb().appointments.length;
    renderApp('/queue', 'nurse');

    const row = (await screen.findByText('Hoàng Thị Mai')).closest('tr')!;
    await user.click(within(row as HTMLElement).getByRole('button', { name: 'Đổi lịch' }));

    const dialog = await screen.findByRole('dialog', { name: 'Đổi lịch hẹn' });
    expect(within(dialog).getByText(/Điều dưỡng có thể đổi lịch hộ bệnh nhân/)).toBeInTheDocument();
    expect(within(dialog).queryByText(/Còn dưới 2 giờ trước giờ khám/)).not.toBeInTheDocument();

    const freeSlots = await within(dialog).findAllByRole('option');
    await user.click(freeSlots[0]!);
    await user.click(within(dialog).getByRole('button', { name: 'Xác nhận đổi lịch' }));

    expect(await screen.findByText('Đã đổi lịch hẹn')).toBeInTheDocument();
    expect(mockDb().appointments.find((a) => a.id === 'a-q3')?.status).toBe('cancelled');
    expect(mockDb().appointments).toHaveLength(beforeCount + 1);
  });

  it('lets a nurse cancel an arrived appointment with reason other only (S14)', async () => {
    const user = userEvent.setup();
    let seenReason: string | undefined;
    server.use(
      http.post('/fhir/Appointment/:id/$cancel', async ({ request }) => {
        seenReason = ((await request.clone().json()) as Parameters).parameter?.[0]?.valueCode;
        return undefined;
      }),
    );
    mockDb().appointments.find((a) => a.id === 'a-q3')!.status = 'arrived';

    renderApp('/queue', 'nurse');
    const row = (await screen.findByText('Hoàng Thị Mai')).closest('tr')!;
    await user.click(within(row as HTMLElement).getByRole('button', { name: 'Hủy lịch' }));

    const dialog = await screen.findByRole('dialog', { name: 'Hủy lịch hẹn' });
    expect(within(dialog).getByRole('textbox', { name: 'Lý do hủy' })).toBeDisabled();
    await user.click(within(dialog).getByRole('button', { name: 'Hủy lịch' }));

    expect(await screen.findByText('Đã hủy lịch hẹn của Hoàng Thị Mai')).toBeInTheDocument();
    expect(seenReason).toBe('other');
    expect(mockDb().appointments.find((a) => a.id === 'a-q3')?.status).toBe('cancelled');
  });

  it('does not offer cancel on an arrived appointment to a doctor', async () => {
    mockDb().appointments.find((a) => a.id === 'a-q3')!.status = 'arrived';
    renderApp('/queue', 'doctor');
    expect(await screen.findByText('Hoàng Thị Mai')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Hủy lịch' })).not.toBeInTheDocument();
  });

  async function fillBooking(user: ReturnType<typeof userEvent.setup>) {
    await user.click(await screen.findByRole('button', { name: 'Đặt lịch hộ' }));
    const dialog = await screen.findByRole('dialog', { name: 'Đặt lịch khám hộ bệnh nhân' });
    await user.type(within(dialog).getByLabelText('Tìm bệnh nhân'), 'Bình');
    await user.click(within(dialog).getByRole('button', { name: 'Tìm kiếm' }));
    await user.click(await within(dialog).findByRole('button', { name: /Trần Văn Bình/ }));
    await user.click(within(dialog).getByRole('textbox', { name: 'Chuyên khoa' }));
    await user.click(await screen.findByRole('option', { name: 'Tim mạch' }));
    await user.click(within(dialog).getByRole('textbox', { name: 'Bác sĩ' }));
    await user.click(await screen.findByRole('option', { name: 'BS. Lê Minh Quân' }));
    await user.click((await within(dialog).findAllByRole('option'))[0]!);
    return dialog;
  }

  it('locks booking inputs and dismissal while the request is active', async () => {
    const user = userEvent.setup();
    let release!: () => void;
    const gate = new Promise<void>((resolve) => {
      release = resolve;
    });
    server.use(
      http.post('/fhir/Appointment/$book', async () => {
        await gate;
        return undefined;
      }),
    );
    renderApp('/queue', 'nurse');
    const dialog = await fillBooking(user);
    await user.click(within(dialog).getByRole('button', { name: 'Đặt lịch' }));

    await waitFor(() => expect(within(dialog).getByRole('textbox', { name: 'Chuyên khoa' })).toBeDisabled());
    expect(within(dialog).getByRole('textbox', { name: 'Bác sĩ' })).toBeDisabled();
    expect(within(dialog).getByRole('button', { name: 'Đóng' })).toBeDisabled();
    await user.keyboard('{Escape}');
    expect(screen.getByRole('dialog', { name: 'Đặt lịch khám hộ bệnh nhân' })).toBeInTheDocument();
    release();
    expect(await screen.findByText('Đã đặt lịch hộ cho Trần Văn Bình')).toBeInTheDocument();
  });

  it('keeps the error visible and retries the same payload with the same idempotency key', async () => {
    const user = userEvent.setup();
    const keys: Array<string | null> = [];
    server.use(
      http.post('/fhir/Appointment/$book', ({ request }) => {
        keys.push(request.headers.get('Idempotency-Key'));
        if (keys.length === 1) return HttpResponse.json({ resourceType: 'OperationOutcome' }, { status: 503 });
        return undefined;
      }),
    );
    renderApp('/queue', 'nurse');
    const dialog = await fillBooking(user);
    await user.click(within(dialog).getByRole('button', { name: 'Đặt lịch' }));
    await waitFor(() => expect(keys).toHaveLength(1));
    await waitFor(() => expect(within(dialog).getByRole('button', { name: 'Đặt lịch' })).toBeEnabled());
    await user.click(within(dialog).getByRole('button', { name: 'Đặt lịch' }));

    expect(await screen.findByText('Đã đặt lịch hộ cho Trần Văn Bình')).toBeInTheDocument();
    expect(keys).toHaveLength(2);
    expect(keys[1]).toBe(keys[0]);
  });

  it('defaults the queue date to the Vietnam calendar day, not the browser day', async () => {
    // 20:00 UTC on 03/11 is already 04/11 03:00 in Vietnam.
    vi.setSystemTime(new Date('2026-11-03T20:00:00Z'));
    renderApp('/queue', 'nurse');
    expect(await screen.findByText(/^thứ tư, 04\/11\/2026/i)).toBeInTheDocument();
  });
});

describe('Queue larger than the fetch cap', () => {
  it('marks the counters as lower bounds instead of showing them as totals', async () => {
    resetMockDb();
    let requests = 0;
    server.use(
      http.get('/fhir/Appointment', () => {
        requests++;
        return HttpResponse.json({
          resourceType: 'Bundle',
          type: 'searchset',
          link: [{ relation: 'next', url: `/fhir/Appointment?_page_token=${requests}` }],
          entry: [{ resource: { resourceType: 'Appointment', id: `a-${requests}`, status: 'booked' } }],
        });
      }),
    );
    renderApp('/queue', 'nurse');

    expect(await screen.findByText('Danh sách quá lớn, chỉ tải được 20 lịch hẹn đầu tiên')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: /^20\+\s*Tất cả/ })).toBeInTheDocument();
  });
});
