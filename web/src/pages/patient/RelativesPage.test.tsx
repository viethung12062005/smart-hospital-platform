import type { Parameters } from '@medplum/fhirtypes';
import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { mockDb, resetMockDb } from '@/mocks/handlers';
import { server } from '@/mocks/server';
import { renderApp } from '@/test/render';

// Explicit UTC instant: Wednesday 04/11/2026 09:00 in Asia/Ho_Chi_Minh.
beforeEach(() => {
  vi.useFakeTimers({ toFake: ['Date'] });
  vi.setSystemTime(new Date('2026-11-04T02:00:00Z'));
  resetMockDb();
});
afterEach(() => {
  vi.useRealTimers();
});

describe('RelativesPage (WEB-35)', () => {
  it('lists self, child, and adult relative with relationship, scope, and expiry', async () => {
    renderApp('/relatives', 'patient');

    expect(await screen.findByText(/Bạn đang quản lý 2 hồ sơ \(tối đa 10\)/)).toBeInTheDocument();

    const table = await screen.findByRole('table');
    const selfRow = within(table).getByText('Nguyễn Thị Lan').closest('tr')!;
    expect(within(selfRow).getByText('Bản thân')).toBeInTheDocument();
    expect(within(selfRow).getByText('Toàn bộ')).toBeInTheDocument();
    expect(within(selfRow).queryByRole('button', { name: 'Thu hồi' })).not.toBeInTheDocument();

    const childRow = screen.getByText('Lê Hoàng Yến').closest('tr')!;
    expect(within(childRow).getByText('Giám hộ')).toBeInTheDocument();
    expect(within(childRow).getByText('Đầy đủ')).toBeInTheDocument();
    expect(within(childRow).getByText('đến sinh nhật 16 tuổi')).toBeInTheDocument();
    expect(within(childRow).getByRole('button', { name: 'Thu hồi' })).toBeInTheDocument();

    const proxyRow = screen.getByText('Trần Văn Bình').closest('tr')!;
    expect(within(proxyRow).getByText('Người được ủy quyền')).toBeInTheDocument();
    expect(within(proxyRow).getByText('Đặt lịch')).toBeInTheDocument();
    expect(within(proxyRow).getByText('04/11/2027')).toBeInTheDocument();
    expect(within(proxyRow).getByRole('button', { name: 'Thu hồi' })).toBeInTheDocument();
  });

  it('adds a child under 16 with guardian declaration and rejects 16+ or missing declaration', async () => {
    const user = userEvent.setup();
    renderApp('/relatives', 'patient');

    await user.click(await screen.findByRole('button', { name: 'Thêm trẻ em' }));
    const dialog = await screen.findByRole('dialog', { name: 'Thêm hồ sơ trẻ em dưới 16 tuổi' });
    expect(within(dialog).getByText(/Nhắc lịch sẽ gửi qua địa chỉ email của người giám hộ/i)).toBeInTheDocument();

    await user.type(within(dialog).getByLabelText('Họ'), 'Nguyễn');
    await user.type(within(dialog).getByLabelText('Tên đệm và tên'), 'Gia Huy');
    await user.type(within(dialog).getByLabelText('Ngày sinh'), '2008-01-01');

    // Age >= 16 and missing declaration rejected
    await user.click(within(dialog).getByRole('button', { name: 'Thêm trẻ em' }));
    expect(await within(dialog).findByText('Chỉ tạo được hồ sơ trẻ em cho người dưới 16 tuổi.')).toBeInTheDocument();
    expect(within(dialog).getByText('Cần xác nhận tư cách cha/mẹ hoặc người giám hộ.')).toBeInTheDocument();

    // Fix birthDate to < 16 and tick declaration
    const birthInput = within(dialog).getByLabelText('Ngày sinh');
    await user.clear(birthInput);
    await user.type(birthInput, '2020-05-10');
    await user.click(within(dialog).getByRole('checkbox', { name: /Tôi là cha\/mẹ hoặc người giám hộ/ }));
    await user.click(within(dialog).getByRole('button', { name: 'Thêm trẻ em' }));

    expect(await screen.findByText('Đã thêm hồ sơ Nguyễn Gia Huy')).toBeInTheDocument();
    const newRow = (await screen.findByText('Nguyễn Gia Huy')).closest('tr')!;
    expect(within(newRow).getByText('Giám hộ')).toBeInTheDocument();
    expect(within(newRow).getByText('đến sinh nhật 16 tuổi')).toBeInTheDocument();
  });

  it('links an adult relative via email OTP with selected scope and expiry date', async () => {
    const user = userEvent.setup();
    renderApp('/relatives', 'patient');

    const p004 = mockDb().patients.find((p) => p.id === 'p-004')!;
    const p004Email = p004.telecom!.find((t) => t.system === 'email')!.value!;
    const p004Phone = p004.telecom!.find((t) => t.system === 'phone')!.value!;
    await user.click(await screen.findByRole('button', { name: 'Thêm người thân' }));
    const dialog = await screen.findByRole('dialog', { name: 'Liên kết hồ sơ người thân' });

    await user.type(within(dialog).getByLabelText(/^Họ và tên người thân/), 'Phạm Quang Dũng');
    await user.type(within(dialog).getByLabelText(/^Ngày sinh/), '1972-11-30');
    await user.type(within(dialog).getByLabelText(/^Email nhận mã OTP/), p004Email);
    await user.type(within(dialog).getByLabelText(/^Số điện thoại/), p004Phone);
    await user.click(within(dialog).getByRole('radio', { name: /Đặt lịch và xem kết quả/ }));
    await user.click(within(dialog).getByRole('button', { name: 'Gửi mã OTP' }));

    expect(await within(dialog).findByText(/mã OTP gồm 6 chữ số đã được gửi tới email/i)).toBeInTheDocument();

    // Wrong OTP shows server error
    const otpBox = within(dialog).getByLabelText('Mã OTP (6 chữ số)');
    await user.type(otpBox, '999999');
    await user.click(within(dialog).getByRole('button', { name: 'Xác nhận liên kết' }));
    expect(await within(dialog).findByText('Mã OTP không đúng hoặc đã hết hạn.')).toBeInTheDocument();

    // Correct OTP confirms link
    await user.clear(otpBox);
    await user.type(otpBox, '123456');
    await user.click(within(dialog).getByRole('button', { name: 'Xác nhận liên kết' }));

    expect(await screen.findByText('Đã liên kết hồ sơ Phạm Quang Dũng')).toBeInTheDocument();
    const newRow = (await screen.findByText('Phạm Quang Dũng')).closest('tr')!;
    expect(within(newRow).getByText('Người được ủy quyền')).toBeInTheDocument();
    expect(within(newRow).getByText('Đặt lịch và xem kết quả')).toBeInTheDocument();
    expect(within(newRow).getByText('04/11/2027')).toBeInTheDocument();
  });

  it('refuses phone-only relative link request and never shows code sent', async () => {
    const user = userEvent.setup();
    renderApp('/relatives', 'patient');

    await user.click(await screen.findByRole('button', { name: 'Thêm người thân' }));
    const dialog = await screen.findByRole('dialog', { name: 'Liên kết hồ sơ người thân' });

    await user.type(within(dialog).getByLabelText(/^Họ và tên người thân/), 'Phạm Quang Dũng');
    await user.type(within(dialog).getByLabelText(/^Ngày sinh/), '1972-11-30');
    await user.type(within(dialog).getByLabelText(/^Số điện thoại/), '0900010112');
    await user.click(within(dialog).getByRole('button', { name: 'Gửi mã OTP' }));

    expect(await within(dialog).findByText(/Mã xác thực hiện chỉ gửi qua email/i)).toBeInTheDocument();
    expect(within(dialog).queryByText(/mã OTP gồm 6 chữ số đã được gửi/i)).not.toBeInTheDocument();
  });

  it('revokes a linked relative after confirmation', async () => {
    const user = userEvent.setup();
    renderApp('/relatives', 'patient');

    const proxyRow = (await screen.findByText('Trần Văn Bình')).closest('tr')!;
    await user.click(within(proxyRow).getByRole('button', { name: 'Thu hồi' }));

    const dialog = await screen.findByRole('dialog', { name: 'Thu hồi liên kết hồ sơ' });
    await user.click(within(dialog).getByRole('button', { name: 'Thu hồi' }));

    expect(await screen.findByText('Đã thu hồi liên kết với Trần Văn Bình')).toBeInTheDocument();
    await waitFor(() => expect(screen.queryByText('Trần Văn Bình')).not.toBeInTheDocument());
    expect(screen.getByText(/Bạn đang quản lý 1 hồ sơ \(tối đa 10\)/)).toBeInTheDocument();
  });

  function mockProfiles(linked: number) {
    server.use(
      http.get('/api/v1/me/profiles', () =>
        HttpResponse.json([
          {
            profileId: 'self',
            patientId: 'p-0',
            displayName: 'Bệnh nhân 0',
            relationship: 'self',
            scope: 'full',
            expiresAt: null,
          },
          ...Array.from({ length: linked }, (_, i) => ({
            profileId: `link-${i + 1}`,
            patientId: `p-${i + 1}`,
            displayName: `Bệnh nhân ${i + 1}`,
            relationship: 'guardian',
            scope: 'full',
            expiresAt: null,
          })),
        ]),
      ),
    );
  }

  it('still allows adding a tenth dependent when self plus nine linked (C23 counts linked profiles only)', async () => {
    mockProfiles(9);
    renderApp('/relatives', 'patient');

    expect(await screen.findByText(/Bạn đang quản lý 9 hồ sơ \(tối đa 10\)/)).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Thêm trẻ em' })).toBeEnabled();
    expect(screen.getByRole('button', { name: 'Thêm người thân' })).toBeEnabled();
  });

  it('disables add buttons when 10 linked profiles are managed', async () => {
    mockProfiles(10);
    renderApp('/relatives', 'patient');

    expect(await screen.findByText(/Bạn đang quản lý 10 hồ sơ \(tối đa 10\)/)).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Thêm trẻ em' })).toBeDisabled();
    expect(screen.getByRole('button', { name: 'Thêm người thân' })).toBeDisabled();
    expect(screen.getByText('Đã đạt giới hạn tối đa 10 hồ sơ cho một tài khoản.')).toBeInTheDocument();
  });

  it('allows choosing a relative when booking an appointment and resets Idempotency-Key on change', async () => {
    const user = userEvent.setup();
    let bookedPatientRef: string | undefined;
    const seenKeys: string[] = [];

    server.use(
      http.post('/fhir/Appointment/$book', async ({ request }) => {
        seenKeys.push(request.headers.get('Idempotency-Key') ?? '');
        const body = (await request.clone().json()) as Parameters;
        bookedPatientRef = body.parameter?.find((p) => p.name === 'patient')?.valueReference?.reference;
        if (seenKeys.length === 1) {
          return HttpResponse.json({ code: 'internal-error', detail: 'Temporary error' }, { status: 503 });
        }
        return undefined;
      }),
    );

    renderApp('/book?specialty=cardiology&practitioner=pr-001', 'patient');
    const slots = await screen.findAllByRole('option');
    await user.click(slots[0]!);
    await user.click(screen.getByRole('button', { name: 'Tiếp tục' }));

    // First attempt for self fails with 503
    await user.click(await screen.findByRole('button', { name: 'Đặt lịch' }));
    expect(await screen.findByText('Temporary error')).toBeInTheDocument();

    // Switch patient to child relative -> clears error and uses a fresh Idempotency-Key
    const picker = await screen.findByRole('textbox', { name: 'Đặt lịch cho' });
    await user.click(picker);
    await user.click(await screen.findByRole('option', { name: 'Lê Hoàng Yến' }));
    expect(screen.queryByText('Temporary error')).not.toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Đặt lịch' }));
    expect(await screen.findByText('Đặt lịch thành công')).toBeInTheDocument();
    expect(bookedPatientRef).toBe('Patient/p-003');
    expect(seenKeys).toHaveLength(2);
    expect(seenKeys[1]).not.toBe(seenKeys[0]);
  });

  it('falls back to self when a refresh removes the selected relative, and never books the stale target', async () => {
    const user = userEvent.setup();
    let bookedPatientRef: string | undefined;
    server.use(
      http.post('/fhir/Appointment/$book', async ({ request }) => {
        const body = (await request.clone().json()) as Parameters;
        bookedPatientRef = body.parameter?.find((p) => p.name === 'patient')?.valueReference?.reference;
        return undefined;
      }),
    );

    renderApp('/book?specialty=cardiology&practitioner=pr-001', 'patient');
    const slots = await screen.findAllByRole('option');
    await user.click(slots[0]!);
    await user.click(screen.getByRole('button', { name: 'Tiếp tục' }));
    await user.click(await screen.findByRole('textbox', { name: 'Đặt lịch cho' }));
    await user.click(await screen.findByRole('option', { name: 'Lê Hoàng Yến' }));

    // The relative's link is revoked/expired: the next refresh returns only the self profile.
    server.use(
      http.get('/api/v1/me/profiles', () =>
        HttpResponse.json([
          {
            profileId: 'self',
            patientId: 'p-001',
            displayName: 'Nguyễn Thị Lan',
            relationship: 'self',
            scope: 'full',
            expiresAt: null,
          },
        ]),
      ),
    );
    window.dispatchEvent(new Event('visibilitychange'));
    await waitFor(() => expect(screen.queryByRole('textbox', { name: 'Đặt lịch cho' })).not.toBeInTheDocument());

    await user.click(screen.getByRole('button', { name: 'Đặt lịch' }));
    expect(await screen.findByText('Đặt lịch thành công')).toBeInTheDocument();
    expect(bookedPatientRef).not.toBe('Patient/p-003');
    expect(bookedPatientRef).toBe(`Patient/${mockDb().patients.find((p) => p.id === 'p-001')!.id}`);
  });

  it('blocks non-patient roles from /relatives', async () => {
    renderApp('/relatives', 'doctor');
    expect(await screen.findByText('Bạn không có quyền xem trang này.')).toBeInTheDocument();
  });
});
