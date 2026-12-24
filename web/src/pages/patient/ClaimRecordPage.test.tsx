import { act, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { mockDb, resetMockDb } from '@/mocks/handlers';
import { server } from '@/mocks/server';
import { renderApp } from '@/test/render';

function unregistered(): void {
  server.use(http.get('/api/v1/me', () => HttpResponse.json({ sub: 'mock-claim-user', roles: ['patient'] })));
}

beforeEach(() => {
  resetMockDb();
});

afterEach(() => {
  vi.useRealTimers();
});

async function fillClaimForm(
  user: ReturnType<typeof userEvent.setup>,
  input: { family: string; given: string; birthDate: string; email?: string; phone?: string },
): Promise<void> {
  await user.type(await screen.findByLabelText(/^Họ/), input.family);
  await user.type(screen.getByLabelText(/^Tên đệm/), input.given);
  await user.type(screen.getByLabelText(/^Ngày sinh/), input.birthDate);
  if (input.email) {
    await user.type(screen.getByLabelText(/^Email đã đăng ký/), input.email);
  }
  if (input.phone) {
    await user.type(screen.getByLabelText(/^Số điện thoại/), input.phone);
  }
}

describe('ClaimRecordPage (WEB-36)', () => {
  it('validates required fields, refuses phone-only requests, and never shows code sent', async () => {
    unregistered();
    let calls = 0;
    server.use(
      http.post('/api/v1/me/claim-record', () => {
        calls++;
        return HttpResponse.json({ status: 'claim-sent' });
      }),
    );

    const user = userEvent.setup();
    renderApp('/claim-record', 'patient');

    await user.click(await screen.findByRole('button', { name: 'Gửi yêu cầu' }));
    expect(await screen.findAllByText('Vui lòng nhập thông tin này.')).toHaveLength(4);

    // Phone-only submission (no email): refused with clear email-only message, never "code sent".
    await fillClaimForm(user, { family: 'Trần', given: 'Văn Bình', birthDate: '1956-09-03', phone: '0900010102' });
    await user.click(screen.getByRole('button', { name: 'Gửi yêu cầu' }));

    expect(await screen.findByText(/Mã xác thực hiện chỉ gửi qua email/i)).toBeInTheDocument();
    expect(screen.queryByLabelText(/^Mã xác thực/)).not.toBeInTheDocument();
    expect(calls).toBe(0);
  });

  it('shows identical neutral banner and OTP errors whether or not a record matches (AC-CL.2)', async () => {
    unregistered();
    const user = userEvent.setup();
    renderApp('/claim-record', 'patient');

    // Non-matching person -> still gets neutral banner and OTP step
    await fillClaimForm(user, {
      family: 'Không',
      given: 'Tồn Tại',
      birthDate: '1980-01-01',
      email: 'no-match@synthetic.example.test',
    });
    await user.click(screen.getByRole('button', { name: 'Gửi yêu cầu' }));

    const noMatchBanner = (
      await screen.findByText(/Nếu thông tin khớp với một hồ sơ tại bệnh viện, mã xác thực 6 chữ số đã được gửi/i)
    ).textContent;

    await user.type(screen.getByLabelText(/^Mã xác thực/), '123456');
    await user.click(screen.getByRole('button', { name: 'Xác nhận liên kết' }));
    const noMatchAlert = await screen.findByText('Mã xác thực không đúng hoặc đã hết hạn.');

    // Reset view with a matching record (p-002) and enter wrong OTP -> exact same neutral banner and error
    resetMockDb();
    const p002 = mockDb().patients.find((p) => p.id === 'p-002')!;
    const p002Email = p002.telecom!.find((t) => t.system === 'email')!.value!;

    const familyBox = screen.getByLabelText(/^Họ/);
    const givenBox = screen.getByLabelText(/^Tên đệm/);
    const birthBox = screen.getByLabelText(/^Ngày sinh/);
    const emailBox = screen.getByLabelText(/^Email đã đăng ký/);
    await user.clear(familyBox);
    await user.type(familyBox, 'Trần');
    await user.clear(givenBox);
    await user.type(givenBox, 'Văn Bình');
    await user.clear(birthBox);
    await user.type(birthBox, p002.birthDate!);
    await user.clear(emailBox);
    await user.type(emailBox, p002Email);
    await user.click(screen.getByRole('button', { name: 'Gửi yêu cầu' }));

    const matchBanner = (
      await screen.findByText(/Nếu thông tin khớp với một hồ sơ tại bệnh viện, mã xác thực 6 chữ số đã được gửi/i)
    ).textContent;
    expect(matchBanner).toBe(noMatchBanner);

    await user.type(screen.getByLabelText(/^Mã xác thực/), '000000');
    await user.click(screen.getByRole('button', { name: 'Xác nhận liên kết' }));
    const matchAlert = await screen.findByText('Mã xác thực không đúng hoặc đã hết hạn.');
    expect(matchAlert.textContent?.replace(/mock-[a-z0-9]+/i, '')).toBe(
      noMatchAlert.textContent?.replace(/mock-[a-z0-9]+/i, ''),
    );
  });

  it('links the matching existing record on valid email OTP without creating a new Patient (AC-CL.1)', async () => {
    unregistered();
    let claimBody: unknown;
    server.use(
      http.post('/api/v1/me/claim-record', async ({ request }) => {
        claimBody = await request.clone().json();
        return undefined;
      }),
    );

    const user = userEvent.setup();
    renderApp('/claim-record', 'patient');
    const beforeCount = mockDb().patients.length;
    const p002 = mockDb().patients.find((p) => p.id === 'p-002')!;
    const p002Email = p002.telecom!.find((t) => t.system === 'email')!.value!;
    const p002Phone = p002.telecom!.find((t) => t.system === 'phone')!.value!;

    // Accent-insensitive name and email + optional +84 phone format
    await fillClaimForm(user, {
      family: 'Tran',
      given: 'Van Binh',
      birthDate: p002.birthDate!,
      email: p002Email,
      phone: `+84${p002Phone.slice(1)}`,
    });
    await user.click(screen.getByRole('button', { name: 'Gửi yêu cầu' }));

    expect(await screen.findByLabelText(/^Mã xác thực/)).toBeInTheDocument();
    expect(claimBody).toEqual({
      name: { family: 'Tran', given: ['Van', 'Binh'] },
      birthDate: p002.birthDate,
      email: p002Email,
      phone: `+84${p002Phone.slice(1)}`,
    });

    await user.type(screen.getByLabelText(/^Mã xác thực/), '123456');
    await user.click(screen.getByRole('button', { name: 'Xác nhận liên kết' }));

    expect((await screen.findAllByText('Đã liên kết hồ sơ bệnh nhân')).length).toBeGreaterThan(0);
    const main = screen.getByRole('main');
    const successAlert = within(main).getByRole('alert');
    expect(successAlert.style.getPropertyValue('--alert-color')).toContain('--mantine-color-shp-');
    expect(successAlert.style.getPropertyValue('--alert-color')).not.toContain('teal');
    expect(within(main).getByRole('link', { name: 'Xem hồ sơ của tôi' })).toHaveAttribute('href', '/profile');
    expect(within(main).getByRole('link', { name: 'Đặt lịch khám' })).toHaveAttribute('href', '/book');
    expect(mockDb().patients).toHaveLength(beforeCount);
  });

  it('enforces a 30-second countdown before resending the email code', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
    unregistered();

    let claimCalls = 0;
    server.use(
      http.post('/api/v1/me/claim-record', () => {
        claimCalls++;
        return HttpResponse.json({ status: 'claim-sent' });
      }),
    );

    const user = userEvent.setup();
    renderApp('/claim-record', 'patient');

    await fillClaimForm(user, {
      family: 'Trần',
      given: 'Văn Bình',
      birthDate: '1956-09-03',
      email: 'p-002@synthetic.example.test',
    });
    await user.click(screen.getByRole('button', { name: 'Gửi yêu cầu' }));

    const resendBtn = await screen.findByRole('button', { name: 'Gửi lại mã (30s)' });
    expect(resendBtn).toBeDisabled();
    expect(claimCalls).toBe(1);

    await act(async () => {
      vi.advanceTimersByTime(29_000);
    });
    expect(screen.getByRole('button', { name: 'Gửi lại mã (1s)' })).toBeDisabled();

    await act(async () => {
      vi.advanceTimersByTime(1_000);
    });
    const enabledResend = screen.getByRole('button', { name: 'Gửi lại mã' });
    expect(enabledResend).toBeEnabled();

    await user.click(enabledResend);
    await waitFor(() => expect(claimCalls).toBe(2));
    expect(screen.getByRole('button', { name: 'Gửi lại mã (30s)' })).toBeDisabled();
  });

  it('locks after 5 wrong OTP attempts and enforces 5 claim requests per account (AC-CL.3)', async () => {
    unregistered();
    const user = userEvent.setup();
    renderApp('/claim-record', 'patient');
    const p002 = mockDb().patients.find((p) => p.id === 'p-002')!;
    const p002Email = p002.telecom!.find((t) => t.system === 'email')!.value!;

    await fillClaimForm(user, { family: 'Trần', given: 'Văn Bình', birthDate: p002.birthDate!, email: p002Email });
    await user.click(screen.getByRole('button', { name: 'Gửi yêu cầu' }));

    const otpBox = await screen.findByLabelText(/^Mã xác thực/);
    for (let i = 0; i < 4; i++) {
      await user.clear(otpBox);
      await user.type(otpBox, '000000');
      await user.click(screen.getByRole('button', { name: 'Xác nhận liên kết' }));
      expect(await screen.findByText('Mã xác thực không đúng hoặc đã hết hạn.')).toBeInTheDocument();
    }

    await user.clear(otpBox);
    await user.type(otpBox, '000000');
    await user.click(screen.getByRole('button', { name: 'Xác nhận liên kết' }));
    expect(await screen.findByText(/nhập sai mã quá nhiều lần/i)).toBeInTheDocument();

    // Re-submit 5 more times to hit 429 otp-rate-limited (1 attempt used above; 4 more succeed, 6th returns 429)
    const familyBox = screen.getByLabelText(/^Họ/);
    for (let i = 0; i < 5; i++) {
      await user.type(familyBox, ' ');
      await user.click(screen.getByRole('button', { name: 'Gửi yêu cầu' }));
      if (i < 4) {
        expect(await screen.findByLabelText(/^Mã xác thực/)).toBeInTheDocument();
      }
    }
    expect(await screen.findByText(/yêu cầu gửi mã quá nhiều lần/i)).toBeInTheDocument();
  });

  it('keeps the form locked while C27 is in flight so a late response cannot open the OTP step for edited details', async () => {
    unregistered();
    let release!: () => void;
    const gate = new Promise<void>((resolve) => {
      release = resolve;
    });
    let claimCalls = 0;
    server.use(
      http.post('/api/v1/me/claim-record', async () => {
        claimCalls++;
        await gate;
        return HttpResponse.json({ status: 'claim-sent' });
      }),
    );

    const user = userEvent.setup();
    renderApp('/claim-record', 'patient');
    await fillClaimForm(user, {
      family: 'Trần',
      given: 'Văn Bình',
      birthDate: '1956-09-03',
      email: 'p-002@synthetic.example.test',
    });
    await user.click(screen.getByRole('button', { name: 'Gửi yêu cầu' }));

    const familyBox = screen.getByLabelText(/^Họ/);
    await waitFor(() => expect(familyBox).toBeDisabled());
    await user.type(familyBox, 'X');
    expect(familyBox).toHaveValue('Trần');
    expect(claimCalls).toBe(1);

    release();
    expect(await screen.findByLabelText(/^Mã xác thực/)).toBeInTheDocument();
    await waitFor(() => expect(screen.getByLabelText(/^Họ/)).toBeEnabled());
    expect(screen.getByLabelText(/^Họ/)).toHaveValue('Trần');
  });

  it('shows localized OTP errors even when the clinical API returns English detail', async () => {
    unregistered();
    const problem = (status: number, code: string) =>
      HttpResponse.json(
        {
          type: `https://shp.example.org/problems/${code}`,
          title: 'Unprocessable',
          status,
          code,
          detail: 'English server detail',
        },
        { status, headers: { 'Content-Type': 'application/problem+json', 'X-Request-Id': 'trace-1' } },
      );
    server.use(http.post('/api/v1/me/claim-record/verify', () => problem(422, 'otp-invalid')));

    const user = userEvent.setup();
    renderApp('/claim-record', 'patient');
    await fillClaimForm(user, {
      family: 'Trần',
      given: 'Văn Bình',
      birthDate: '1956-09-03',
      email: 'p-002@synthetic.example.test',
    });
    await user.click(screen.getByRole('button', { name: 'Gửi yêu cầu' }));
    await user.type(await screen.findByLabelText(/^Mã xác thực/), '000000');
    await user.click(screen.getByRole('button', { name: 'Xác nhận liên kết' }));

    expect(await screen.findByText('Mã xác thực không đúng hoặc đã hết hạn.')).toBeInTheDocument();
    expect(screen.queryByText('English server detail')).not.toBeInTheDocument();

    server.use(http.post('/api/v1/me/claim-record/verify', () => problem(429, 'otp-locked')));
    await user.click(screen.getByRole('button', { name: 'Xác nhận liên kết' }));
    expect(await screen.findByText(/nhập sai mã quá nhiều lần/i)).toBeInTheDocument();
    expect(screen.queryByText('English server detail')).not.toBeInTheDocument();
  });

  it('directs the user to the reception desk when the record is already linked to another account (AC-CL.4)', async () => {
    unregistered();
    const user = userEvent.setup();
    renderApp('/claim-record', 'patient');
    const p001 = mockDb().patients.find((p) => p.id === 'p-001')!;
    const p001Email = p001.telecom!.find((t) => t.system === 'email')!.value!;

    await fillClaimForm(user, { family: 'Nguyễn', given: 'Thị Lan', birthDate: p001.birthDate!, email: p001Email });
    await user.click(screen.getByRole('button', { name: 'Gửi yêu cầu' }));

    await user.type(await screen.findByLabelText(/^Mã xác thực/), '123456');
    await user.click(screen.getByRole('button', { name: 'Xác nhận liên kết' }));

    expect(await screen.findByText('Cần xác minh tại quầy tiếp đón')).toBeInTheDocument();
    expect(screen.getByText(/đã được liên kết với một tài khoản khác/i)).toBeInTheDocument();
  });

  it('provides entry links from /profile and DuplicateNotice, informs linked users, and blocks non-patients', async () => {
    unregistered();
    renderApp('/profile', 'patient');
    expect(await screen.findByRole('link', { name: 'Tôi đã từng khám tại bệnh viện' })).toHaveAttribute(
      'href',
      '/claim-record',
    );

    // Default signed-in patient (already has fhirUser)
    server.resetHandlers();
    resetMockDb();
    renderApp('/claim-record', 'patient');
    expect(await screen.findByText('Tài khoản đã có hồ sơ')).toBeInTheDocument();

    // Non-patient role
    renderApp('/claim-record', 'doctor');
    expect(await screen.findByText('Bạn không có quyền xem trang này.')).toBeInTheDocument();
  });
});
