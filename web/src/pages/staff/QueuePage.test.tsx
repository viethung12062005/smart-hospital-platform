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
import { resetDirectoryLookupLimiter } from '@/hooks/useDirectoryNames';
import { mockDb, resetMockDb } from '@/mocks/handlers';
import { server } from '@/mocks/server';
import { renderApp } from '@/test/render';

// Wednesday 04/11/2026 09:00 local system time: matches queue appointments in createDb().
beforeEach(() => {
  vi.useFakeTimers({ toFake: ['Date'] });
  vi.setSystemTime(new Date(2026, 10, 4, 9, 0, 0));
  resetMockDb();
  resetDirectoryLookupLimiter();
});
afterEach(() => {
  resetDirectoryLookupLimiter();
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

  it('does not search patients by name with fewer than 3 characters (AC-SP.1)', async () => {
    const user = userEvent.setup();
    let searches = 0;
    server.use(
      http.post('/fhir/Patient/_search', () => {
        searches += 1;
        return undefined;
      }),
    );

    renderApp('/queue', 'nurse');
    await user.click(await screen.findByRole('button', { name: 'Đặt lịch hộ' }));
    const dialog = await screen.findByRole('dialog', { name: 'Đặt lịch khám hộ bệnh nhân' });

    await user.type(within(dialog).getByLabelText('Tìm bệnh nhân'), 'Bi');
    await user.click(within(dialog).getByRole('button', { name: 'Tìm kiếm' }));
    expect(searches).toBe(0);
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

  it('loads only one page initially, indicates more rows, and finds a late appointment beyond 2,000 rows by patient name or practitioner', async () => {
    const user = userEvent.setup();
    const appointmentRequests: URL[] = [];
    const latePatient: Patient = {
      resourceType: 'Patient',
      id: 'p-late-2001',
      active: true,
      meta: { versionId: '1' },
      identifier: [{ system: 'urn:shp:mrn', value: 'BN-2026-002001' }],
      name: [{ family: 'Phạm', given: ['Thanh Tùng'] }],
      gender: 'male',
      birthDate: '1991-05-10',
    };
    const lateAppt = {
      resourceType: 'Appointment' as const,
      id: 'a-late-2001',
      meta: { versionId: '1' },
      status: 'booked' as const,
      start: '2026-11-04T19:30:00+07:00',
      end: '2026-11-04T20:00:00+07:00',
      specialty: [{ coding: [{ code: 'cardiology' }] }],
      participant: [
        { actor: { reference: 'Patient/p-late-2001', display: 'Phạm Thanh Tùng' }, status: 'accepted' as const },
        { actor: { reference: 'Practitioner/pr-002', display: 'BS. Phạm Thu Trang' }, status: 'accepted' as const },
      ],
    };
    const page1Appt = {
      resourceType: 'Appointment' as const,
      id: 'a-page-1',
      meta: { versionId: '1' },
      status: 'booked' as const,
      start: '2026-11-04T08:00:00+07:00',
      end: '2026-11-04T08:30:00+07:00',
      specialty: [{ coding: [{ code: 'cardiology' }] }],
      participant: [
        { actor: { reference: 'Patient/p-005', display: 'Hoàng Thị Mai' }, status: 'accepted' as const },
        { actor: { reference: 'Practitioner/pr-001', display: 'BS. Lê Minh Quân' }, status: 'accepted' as const },
      ],
    };
    const page2Appt = {
      resourceType: 'Appointment' as const,
      id: 'a-page-2',
      meta: { versionId: '1' },
      status: 'booked' as const,
      start: '2026-11-04T08:30:00+07:00',
      end: '2026-11-04T09:00:00+07:00',
      specialty: [{ coding: [{ code: 'cardiology' }] }],
      participant: [
        { actor: { reference: 'Patient/p-006', display: 'Vũ Minh Khang' }, status: 'accepted' as const },
        { actor: { reference: 'Practitioner/pr-001', display: 'BS. Lê Minh Quân' }, status: 'accepted' as const },
      ],
    };

    server.use(
      http.post('/fhir/Patient/_search', async ({ request }) => {
        const form = new URLSearchParams(await request.text());
        const name = (form.get('name') ?? '').toLowerCase();
        const matches = name.includes('tùng') || name.includes('tung') ? [latePatient] : [];
        return HttpResponse.json({
          resourceType: 'Bundle',
          type: 'searchset',
          entry: matches.map((resource) => ({ resource })),
        });
      }),
      http.get('/fhir/Appointment', ({ request }) => {
        const url = new URL(request.url);
        appointmentRequests.push(url);
        const patient = url.searchParams.get('patient');
        const practitioner = url.searchParams.get('practitioner');
        const pageToken = url.searchParams.get('_page_token');
        if (patient === 'Patient/p-late-2001' || practitioner === 'Practitioner/pr-002') {
          return HttpResponse.json({
            resourceType: 'Bundle',
            type: 'searchset',
            entry: [{ resource: lateAppt }],
          });
        }
        if (!pageToken) {
          return HttpResponse.json({
            resourceType: 'Bundle',
            type: 'searchset',
            link: [{ relation: 'next', url: '/fhir/Appointment?_page_token=tok-2' }],
            entry: [{ resource: page1Appt }],
          });
        }
        if (pageToken === 'tok-2') {
          return HttpResponse.json({
            resourceType: 'Bundle',
            type: 'searchset',
            link: [{ relation: 'next', url: '/fhir/Appointment?_page_token=tok-3' }],
            entry: [{ resource: page2Appt }],
          });
        }
        return HttpResponse.json({ resourceType: 'Bundle', type: 'searchset', entry: [] });
      }),
    );

    renderApp('/queue', 'nurse');
    expect(await screen.findByText('Hoàng Thị Mai')).toBeInTheDocument();

    // First screen must load with exactly ONE page, never walking all pages up front.
    expect(appointmentRequests).toHaveLength(1);
    expect(screen.getByText(/còn thêm kết quả/i)).toBeInTheDocument();
    const loadMoreBtn = screen.getByRole('button', { name: 'Xem thêm' });
    await user.click(loadMoreBtn);
    expect(await screen.findByText('Vũ Minh Khang')).toBeInTheDocument();
    expect(appointmentRequests[1]?.searchParams.get('_page_token')).toBe('tok-2');

    // Search by patient name finds the appointment beyond row 2,000 via server-side patient filter.
    const searchInput = screen.getByRole('textbox', { name: /Tìm bệnh nhân/i });
    await user.type(searchInput, 'Thanh Tùng');
    expect(await screen.findByText('Phạm Thanh Tùng')).toBeInTheDocument();
    expect(appointmentRequests.some((u) => u.searchParams.get('patient') === 'Patient/p-late-2001')).toBe(true);

    // Clear patient search and filter by practitioner via server-side practitioner filter.
    await user.clear(searchInput);
    expect(await screen.findByText('Hoàng Thị Mai')).toBeInTheDocument();
    const doctorFilter = screen.getByRole('textbox', { name: /Lọc theo bác sĩ/i });
    await user.click(doctorFilter);
    await user.click(await screen.findByRole('option', { name: /BS\. Phạm Thu Trang/ }));
    expect(await screen.findByText('Phạm Thanh Tùng')).toBeInTheDocument();
    expect(appointmentRequests.some((u) => u.searchParams.get('practitioner') === 'Practitioner/pr-002')).toBe(true);
  });
});

describe('QueuePage search, names and paging', () => {
  const patient = (n: number): Patient => ({
    resourceType: 'Patient',
    id: `p-x${n}`,
    identifier: [{ system: 'urn:shp:mrn', value: `BN-2026-9${String(n).padStart(5, '0')}` }],
    name: [{ family: 'Đỗ', given: [`Khách ${n}`] }],
    birthDate: '1990-03-07',
  });
  const appointment = (n: number, display = true) => ({
    resourceType: 'Appointment' as const,
    id: `a-x${n}`,
    meta: { versionId: '1' },
    status: 'booked' as const,
    start: `2026-11-04T10:${String(n % 60).padStart(2, '0')}:00+07:00`,
    end: '2026-11-04T11:30:00+07:00',
    participant: [
      {
        actor: { reference: `Patient/p-x${n}`, ...(display ? { display: `Đỗ Khách ${n}` } : {}) },
        status: 'accepted' as const,
      },
      { actor: { reference: 'Practitioner/pr-001' }, status: 'accepted' as const },
    ],
  });
  const bundle = (resources: readonly object[], next?: string) =>
    HttpResponse.json({
      resourceType: 'Bundle',
      type: 'searchset',
      ...(next ? { link: [{ relation: 'next', url: `/fhir/Appointment?_page_token=${next}` }] } : {}),
      entry: resources.map((resource) => ({ resource })),
    });
  const matches = (patients: readonly Patient[]) => http.post('/fhir/Patient/_search', () => bundle(patients));
  const search = async (user: ReturnType<typeof userEvent.setup>, text: string) =>
    user.type(await screen.findByRole('textbox', { name: /Tìm bệnh nhân/i }), text);
  const tiles = () => [...document.querySelectorAll('.shp-kpi .n')].map((n) => n.textContent);
  const dashes = ['—', '—', '—', '—', '—', '—'];

  it('shows both of two matched patients and refreshes their rows after a cancel', async () => {
    const user = userEvent.setup();
    const found = mockDb().patients.filter((p) => p.id === 'p-005' || p.id === 'p-006');
    server.use(matches(found));
    renderApp('/queue', 'nurse');
    await search(user, 'Khách');
    expect(await screen.findByText(/Tìm thấy 2 bệnh nhân khớp/)).toBeInTheDocument();
    const mrn = found[0]!.identifier!.find((i) => i.system === 'urn:shp:mrn')!.value!;
    expect(screen.getByRole('button', { name: new RegExp(`${mrn} · \\d{2}/\\d{2}/\\d{4}`) })).toBeInTheDocument();
    const row = (await screen.findByRole('link', { name: 'Hoàng Thị Mai' })).closest('tr') as HTMLElement;
    expect(await screen.findByRole('link', { name: 'Vũ Minh Khang' })).toBeInTheDocument();

    await user.click(within(row).getByRole('button', { name: 'Hủy lịch' }));
    const dialog = await screen.findByRole('dialog', { name: 'Hủy lịch hẹn' });
    await user.click(within(dialog).getByRole('button', { name: 'Hủy lịch' }));
    await screen.findByText('Đã hủy lịch hẹn của Hoàng Thị Mai');
    await waitFor(() => {
      const after = screen.getByRole('link', { name: 'Hoàng Thị Mai' }).closest('tr') as HTMLElement;
      expect(within(after).getByText('Đã hủy')).toBeInTheDocument();
    });
  });

  it.each(['an', 'A\u0301n'])('does not search for a name of two letters (%j)', async (text) => {
    const user = userEvent.setup();
    let searches = 0;
    server.use(
      http.post('/fhir/Patient/_search', () => {
        searches += 1;
        return bundle([]);
      }),
    );
    renderApp('/queue', 'nurse');
    await search(user, text);
    expect(await screen.findByText('Nhập ít nhất 3 ký tự để tìm bệnh nhân trên máy chủ.')).toBeInTheDocument();
    await new Promise((resolve) => setTimeout(resolve, 400)); // longer than the 200 ms debounce
    expect(searches).toBe(0);
    await search(user, 'h');
    await waitFor(() => expect(searches).toBe(1));
  });

  it.each([
    { total: 6, label: /Có 6 bệnh nhân khớp/ },
    { total: 50, label: /Có 50\+ bệnh nhân khớp/ },
  ])('lists all $total matches without presenting an empty queue', async ({ total, label }) => {
    const user = userEvent.setup();
    server.use(matches(Array.from({ length: total }, (_, i) => patient(i + 1))));
    renderApp('/queue', 'nurse');
    await search(user, 'Khách');
    expect(await screen.findByText(label)).toHaveTextContent('SĐT hay mã BN');
    expect(screen.getAllByRole('button', { name: /Đỗ Khách \d+ · BN-2026-9\d+ · 07\/03\/1990/ })).toHaveLength(total);
    expect(screen.queryByText('Chưa có dữ liệu')).not.toBeInTheDocument();
    expect(tiles()).toEqual(dashes);
  });

  it('does not present a failed patient search as an empty queue', async () => {
    const user = userEvent.setup();
    server.use(http.post('/fhir/Patient/_search', () => new HttpResponse(null, { status: 500 })));
    renderApp('/queue', 'nurse');
    expect(await screen.findByText('Hoàng Thị Mai')).toBeInTheDocument();
    await search(user, 'Khách');
    await waitFor(() => expect(tiles()).toEqual(dashes));
    expect(screen.queryByText('Hoàng Thị Mai')).not.toBeInTheDocument();
    expect(screen.queryByText('Chưa có dữ liệu')).not.toBeInTheDocument();
  });

  it('sends status, patient and practitioner together for every matched patient', async () => {
    const user = userEvent.setup();
    const requests: URLSearchParams[] = [];
    server.use(
      matches([patient(1), patient(2)]),
      http.get('/fhir/Appointment', ({ request }) => {
        requests.push(new URL(request.url).searchParams);
        return bundle([]);
      }),
    );
    renderApp('/queue?status=booked', 'nurse');
    await user.click(await screen.findByRole('textbox', { name: /Lọc theo bác sĩ/i }));
    await user.click(await screen.findByRole('option', { name: /BS\. Lê Minh Quân/ }));
    await search(user, 'Khách');
    await waitFor(() => {
      const combined = requests.filter(
        (q) => q.get('status') === 'booked' && q.get('practitioner') === 'Practitioner/pr-001' && q.get('patient'),
      );
      expect(new Set(combined.map((q) => q.get('patient')))).toEqual(new Set(['Patient/p-x1', 'Patient/p-x2']));
    });
  });

  it('keeps "load more" reachable when the doctor mode filter leaves no rows', async () => {
    const user = userEvent.setup();
    server.use(
      http.get('/fhir/Appointment', ({ request }) => {
        const second = new URL(request.url).searchParams.has('_page_token');
        const mine = appointment(second ? 2 : 1);
        mine.participant[1]!.actor.reference = 'Practitioner/pr-001';
        return bundle([mine], second ? undefined : 'tok-2');
      }),
    );
    renderApp('/queue', 'doctor');
    expect(await screen.findByText('Đỗ Khách 1')).toBeInTheDocument();
    await search(user, 'Khách 2');
    expect(screen.getByText('Chưa có dữ liệu')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Xem thêm' }));
    expect(await screen.findByText('Đỗ Khách 2')).toBeInTheDocument();
  });

  it('names every loaded row without display, past 20 rows and across "load more"', async () => {
    const user = userEvent.setup();
    server.use(
      http.get('/fhir/Appointment', ({ request }) => {
        const from = new URL(request.url).searchParams.has('_page_token') ? 26 : 1;
        const page = Array.from({ length: 25 }, (_, i) => appointment(from + i, false));
        return bundle(page, from === 1 ? 'tok-2' : undefined);
      }),
      http.get('/fhir/Patient/:id', ({ params }) => HttpResponse.json(patient(Number(String(params.id).slice(3))))),
    );
    renderApp('/queue', 'nurse');
    expect(await screen.findByRole('link', { name: 'Đỗ Khách 25' })).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Xem thêm' }));
    await waitFor(() => expect(screen.getAllByRole('link', { name: /^Đỗ Khách \d+$/ })).toHaveLength(50), {
      timeout: 10_000,
    });
  }, 30_000);

  it('shows neutral doctor text, not an id, in the reschedule dialog', async () => {
    const user = userEvent.setup();
    server.use(
      http.get('/fhir/Appointment', () => bundle([appointment(1)])),
      http.get('/fhir/Practitioner', () => bundle([])),
    );
    renderApp('/queue', 'nurse');
    const row = (await screen.findByText('Đỗ Khách 1')).closest('tr') as HTMLElement;
    await user.click(within(row).getByRole('button', { name: 'Đổi lịch' }));
    const dialog = await screen.findByRole('dialog');
    expect(await within(dialog).findByText(/Chưa cập nhật bác sĩ/)).toBeInTheDocument();
    expect(within(dialog).queryByText(/BS #/)).not.toBeInTheDocument();
  });

  it('uses a name-only search placeholder for doctors and full search hint for nurses', async () => {
    const doctorView = renderApp('/queue', 'doctor');
    const doctorBox = await screen.findByRole('textbox', { name: /Tìm bệnh nhân/i });
    expect(doctorBox).toHaveAttribute('placeholder', 'Tìm theo tên bệnh nhân…');
    expect(doctorBox.getAttribute('placeholder')).not.toMatch(/SĐT|mã BN/i);
    doctorView.unmount();

    renderApp('/queue', 'nurse');
    const nurseBox = await screen.findByRole('textbox', { name: /Tìm bệnh nhân/i });
    expect(nurseBox).toHaveAttribute('placeholder', 'Tìm tên, SĐT hoặc mã BN…');
  });

  it('hides stale unfiltered queue errors once multi-patient search succeeds', async () => {
    const user = userEvent.setup();
    server.use(
      matches([patient(1), patient(2)]),
      http.get('/fhir/Appointment', ({ request }) => {
        const patientParam = new URL(request.url).searchParams.get('patient');
        if (!patientParam) {
          return HttpResponse.json({ code: 'server-error', detail: 'Lỗi tải hàng đợi mặc định' }, { status: 500 });
        }
        if (patientParam === 'Patient/p-x1') return bundle([appointment(1)]);
        if (patientParam === 'Patient/p-x2') return bundle([appointment(2)]);
        return bundle([]);
      }),
    );

    renderApp('/queue', 'nurse');
    expect(await screen.findByText('Lỗi tải hàng đợi mặc định')).toBeInTheDocument();

    await search(user, 'Khách');
    expect(await screen.findByRole('link', { name: 'Đỗ Khách 1' })).toBeInTheDocument();
    expect(await screen.findByRole('link', { name: 'Đỗ Khách 2' })).toBeInTheDocument();
    expect(screen.queryByText('Lỗi tải hàng đợi mặc định')).not.toBeInTheDocument();
  });

  it('shows unknown doctor without a stray leading separator in reschedule dialog when practitioner is absent', async () => {
    const user = userEvent.setup();
    const apptNoDoctor = {
      ...appointment(1),
      serviceType: [{ coding: [{ system: 'urn:shp:specialty', code: 'cardiology' }] }],
      participant: [{ actor: { reference: 'Patient/p-x1', display: 'Đỗ Khách 1' }, status: 'accepted' as const }],
    };
    server.use(
      http.get('/fhir/Appointment', () => bundle([apptNoDoctor])),
      http.get('/fhir/Practitioner', () => bundle([])),
    );
    renderApp('/queue', 'nurse');
    const row = (await screen.findByText('Đỗ Khách 1')).closest('tr') as HTMLElement;
    await user.click(within(row).getByRole('button', { name: 'Đổi lịch' }));
    const dialog = await screen.findByRole('dialog');
    expect(await within(dialog).findByText('Chưa cập nhật bác sĩ · Tim mạch')).toBeInTheDocument();
    expect(within(dialog).queryByText(/^\s*·/)).not.toBeInTheDocument();
    expect(within(dialog).queryByText(/BS #/)).not.toBeInTheDocument();
  });

  it('shows neutral doctor text, not BS #id, in the cancel-on-behalf dialog', async () => {
    const user = userEvent.setup();
    server.use(
      http.get('/fhir/Appointment', () => bundle([appointment(1)])),
      http.get('/fhir/Practitioner', () => bundle([])),
    );
    renderApp('/queue', 'nurse');
    const row = (await screen.findByText('Đỗ Khách 1')).closest('tr') as HTMLElement;
    await user.click(within(row).getByRole('button', { name: 'Hủy lịch' }));
    const dialog = await screen.findByRole('dialog', { name: 'Hủy lịch hẹn' });
    expect(await within(dialog).findByText(/Chưa cập nhật bác sĩ/)).toBeInTheDocument();
    expect(within(dialog).queryByText(/BS #/)).not.toBeInTheDocument();
  });
});
