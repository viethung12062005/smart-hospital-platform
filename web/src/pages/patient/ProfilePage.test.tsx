import { screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { beforeEach, describe, expect, it } from 'vitest';
import { mockDb, resetMockDb } from '@/mocks/handlers';
import { server } from '@/mocks/server';
import { renderApp } from '@/test/render';
import { validateOverrideReason, validateRegistration } from './registrationForm';

beforeEach(() => {
  resetMockDb();
});

/** A signed-in patient account that has no medical record yet (no fhirUser). */
function unregistered(): void {
  server.use(http.get('/api/v1/me', () => HttpResponse.json({ sub: 'mock-patient', roles: ['patient'] })));
}

async function fillForm(user: ReturnType<typeof userEvent.setup>, phone: string, birthDate: string): Promise<void> {
  await user.type(await screen.findByLabelText(/^Họ/), 'Pham');
  await user.type(screen.getByLabelText(/^Tên đệm/), 'Minh Chau');
  await user.type(screen.getByLabelText(/^Ngày sinh/), birthDate);
  await user.click(screen.getByRole('textbox', { name: /^Giới tính/ }));
  await user.click(await screen.findByRole('option', { name: 'Nữ' }));
  await user.type(screen.getByLabelText(/^Điện thoại/), phone);
}

describe('registration form validation', () => {
  it('rejects empty, malformed and impossible values', () => {
    const e = validateRegistration(
      { family: '', given: '', phone: '123', email: 'x', gender: '', birthDate: '2999-01-01', language: 'vi' },
      new Date(2026, 10, 4),
    );
    expect(Object.keys(e).sort()).toEqual(['birthDate', 'email', 'family', 'gender', 'given', 'phone']);
    expect(
      validateRegistration(
        { family: 'A', given: 'B', phone: '+84901234567', gender: 'male', birthDate: '1985-03-14', language: 'vi' },
        new Date(2026, 10, 4),
      ),
    ).toEqual({});
  });
});

// TC-AC-01.2: duplicate phone + date of birth is refused without creating a record or leaking the old one.
describe('self-registration (patient)', () => {
  it('registers a new account and creates the record', async () => {
    unregistered();
    const user = userEvent.setup();
    renderApp('/profile', 'patient');
    const before = mockDb().patients.length;

    await fillForm(user, '0911222333', '1990-05-20');
    await user.click(screen.getByLabelText(/đồng ý với điều khoản/));
    await user.click(screen.getByRole('button', { name: 'Đăng ký' }));

    await waitFor(() => expect(mockDb().patients).toHaveLength(before + 1));
    expect(mockDb().patients.at(-1)?.name?.[0]?.family).toBe('Pham');
  });

  it('shows the duplicate notice on 422 and creates nothing', async () => {
    unregistered();
    const user = userEvent.setup();
    renderApp('/profile', 'patient');
    const existing = mockDb().patients[0]!;
    const before = mockDb().patients.length;

    await fillForm(user, existing.telecom![0]!.value!, existing.birthDate!);
    await user.click(screen.getByLabelText(/đồng ý với điều khoản/));
    await user.click(screen.getByRole('button', { name: 'Đăng ký' }));

    expect(await screen.findByText('Có thể đã có hồ sơ')).toBeInTheDocument();
    expect(mockDb().patients).toHaveLength(before);

    // AC-01.2: the self-claim of the existing record is offered and opens the claim flow.
    const claim = screen.getByRole('link', { name: 'Liên kết hồ sơ đã có' });
    expect(claim).toHaveAttribute('href', '/claim-record');
    await user.click(claim);
    expect(await screen.findByRole('heading', { name: 'Tôi đã từng khám tại bệnh viện' })).toBeInTheDocument();
  });

  it('keeps the Idempotency-Key after a 5xx so that the retry is the same request', async () => {
    unregistered();
    const keys: (string | null)[] = [];
    server.use(
      http.post('/api/v1/registration', ({ request }) => {
        keys.push(request.headers.get('Idempotency-Key'));
        if (keys.length === 1) return HttpResponse.json({ code: 'unavailable' }, { status: 503 });
        return undefined;
      }),
    );
    const user = userEvent.setup();
    renderApp('/profile', 'patient');
    await fillForm(user, '0911222333', '1990-05-20');
    await user.click(screen.getByLabelText(/đồng ý với điều khoản/));
    await user.click(screen.getByRole('button', { name: 'Đăng ký' }));
    await waitFor(() => expect(keys).toHaveLength(1));
    await user.click(await screen.findByRole('button', { name: 'Đăng ký' }));
    await waitFor(() => expect(keys).toHaveLength(2));
    expect(keys[1]).toBe(keys[0]);
  });

  it('does not submit without the terms consent', async () => {
    unregistered();
    renderApp('/profile', 'patient');
    expect(await screen.findByRole('button', { name: 'Đăng ký' })).toBeDisabled();
  });

  it('shows a field error for an invalid phone number', async () => {
    unregistered();
    const user = userEvent.setup();
    renderApp('/profile', 'patient');
    await fillForm(user, '123', '1990-05-20');
    await user.click(screen.getByLabelText(/đồng ý với điều khoản/));
    await user.click(screen.getByRole('button', { name: 'Đăng ký' }));
    expect(await screen.findByText(/Nhập số điện thoại Việt Nam hợp lệ/)).toBeInTheDocument();
  });
});

// TC-AC-01.1 / TC-AC-01.3: a patient sees only their own record; each edit is a new version.
describe('my profile (patient)', () => {
  it('shows the own record with the identity fields locked', async () => {
    renderApp('/profile', 'patient');
    const name = await screen.findByLabelText('Họ tên');
    expect(name).toHaveValue('Nguyễn Thị Lan');
    expect(name).toBeDisabled();
    expect(screen.getByLabelText('Ngày sinh')).toBeDisabled();
    expect(screen.getByLabelText('Giới tính')).toBeDisabled();
    expect(screen.getByLabelText('Mã BN')).toBeDisabled();
    expect(screen.getByLabelText(/^Điện thoại/)).toBeEnabled();
  });

  it('saves a new phone number as a new version', async () => {
    const user = userEvent.setup();
    renderApp('/profile', 'patient');
    const phone = await screen.findByLabelText(/^Điện thoại/);
    await user.clear(phone);
    await user.type(phone, '0987654321');
    await user.click(screen.getByRole('button', { name: 'Lưu' }));

    expect(await screen.findByText('Đã lưu hồ sơ')).toBeInTheDocument();
    const p = mockDb().patients.find((x) => x.id === 'p-001')!;
    expect(p.meta?.versionId).toBe('2');
    expect(p.telecom?.find((t) => t.system === 'phone')?.value).toBe('+84987654321');
  });

  it('reports a stale version (412), reloads it and saves on the retry', async () => {
    const user = userEvent.setup();
    renderApp('/profile', 'patient');
    const phone = await screen.findByLabelText(/^Điện thoại/);
    mockDb().patients.find((x) => x.id === 'p-001')!.meta = { versionId: '5' };
    await user.clear(phone);
    await user.type(phone, '0987654321');
    await user.click(screen.getByRole('button', { name: 'Lưu' }));
    expect(await screen.findByText('Dữ liệu đã thay đổi, hãy tải lại.')).toBeInTheDocument();
    // The typed change is kept and the retry is sent with the reloaded version.
    expect(screen.getByLabelText(/^Điện thoại/)).toHaveValue('0987654321');
    await user.click(screen.getByRole('button', { name: 'Lưu' }));
    expect(await screen.findByText('Đã lưu hồ sơ')).toBeInTheDocument();
    const p = mockDb().patients.find((x) => x.id === 'p-001')!;
    expect(p.meta?.versionId).toBe('6');
    expect(p.telecom?.find((t) => t.system === 'phone')?.value).toBe('+84987654321');
  });
});

describe('front-desk registration (nurse)', () => {
  it('creates a record complying with strict FHIR Patient profile rules and offers to open it', async () => {
    let postedBody: Record<string, unknown> | undefined;
    server.use(
      http.post('/fhir/Patient', async ({ request }) => {
        postedBody = (await request.clone().json()) as Record<string, unknown>;
        return undefined;
      }),
    );
    const user = userEvent.setup();
    renderApp('/registration', 'nurse');
    const before = mockDb().patients.length;
    await fillForm(user, '0933444555', '1975-01-02');
    await user.click(screen.getByRole('button', { name: 'Đăng ký' }));
    expect(await screen.findByRole('link', { name: 'Mở hồ sơ' })).toBeInTheDocument();
    expect(mockDb().patients).toHaveLength(before + 1);
    expect(postedBody).toMatchObject({
      resourceType: 'Patient',
      active: true,
      name: [{ use: 'official', text: 'Pham Minh Chau', family: 'Pham', given: ['Minh', 'Chau'] }],
      telecom: [{ system: 'phone', value: '+84933444555' }],
      communication: [{ language: { coding: [{ system: 'urn:ietf:bcp:47', code: 'vi' }] } }],
    });
    expect((postedBody?.communication as Record<string, unknown>[])[0]).not.toHaveProperty('preferred');
    expect(postedBody).not.toHaveProperty('address');
  });

  it('reports a duplicate on 422 and creates nothing without an override', async () => {
    const user = userEvent.setup();
    renderApp('/registration', 'nurse');
    const existing = mockDb().patients[0]!;
    const before = mockDb().patients.length;
    await fillForm(user, existing.telecom![0]!.value!, existing.birthDate!);
    await user.click(screen.getByRole('button', { name: 'Đăng ký' }));
    expect(await screen.findByText('Có thể trùng hồ sơ')).toBeInTheDocument();
    // The patient-facing advice (link your record, ask at the counter) is not shown to the nurse.
    expect(screen.queryByText('Có thể đã có hồ sơ')).not.toBeInTheDocument();
    expect(mockDb().patients).toHaveLength(before);
  });

  it('creates the record anyway with a reason, sent as forceCreate and X-Duplicate-Override-Reason', async () => {
    const seen: { url: string; reason: string | null; key: string | null }[] = [];
    server.use(
      http.post('/fhir/Patient', ({ request }) => {
        seen.push({
          url: request.url,
          reason: request.headers.get('X-Duplicate-Override-Reason'),
          key: request.headers.get('Idempotency-Key'),
        });
        return undefined;
      }),
    );
    const user = userEvent.setup();
    renderApp('/registration', 'nurse');
    const existing = mockDb().patients[0]!;
    const before = mockDb().patients.length;
    await fillForm(user, existing.telecom![0]!.value!, existing.birthDate!);
    await user.click(screen.getByRole('button', { name: 'Đăng ký' }));
    const anyway = await screen.findByRole('button', { name: 'Vẫn tạo hồ sơ' });

    await user.click(anyway);
    expect(await screen.findByText('Vui lòng nhập thông tin này.')).toBeInTheDocument();
    expect(seen).toHaveLength(1);

    await user.type(screen.getByLabelText(/^Lý do vẫn tạo hồ sơ/), 'Checked ID card, different person');
    await user.click(screen.getByRole('button', { name: 'Vẫn tạo hồ sơ' }));
    expect(await screen.findByRole('link', { name: 'Mở hồ sơ' })).toBeInTheDocument();
    expect(mockDb().patients).toHaveLength(before + 1);
    expect(seen).toHaveLength(2);
    expect(new URL(seen[1]!.url).searchParams.get('forceCreate')).toBe('true');
    expect(new URL(seen[0]!.url).searchParams.has('forceCreate')).toBe(false);
    expect(seen[1]!.reason).toBe('Checked ID card, different person');
    // The 422 was a definite answer, so the override is a new request with a new key.
    expect(seen[1]!.key).not.toBe(seen[0]!.key);
  });

  it('keeps the Idempotency-Key after a network error so that the retry is the same request', async () => {
    const keys: (string | null)[] = [];
    server.use(
      http.post('/fhir/Patient', ({ request }) => {
        keys.push(request.headers.get('Idempotency-Key'));
        if (keys.length === 1) return HttpResponse.error();
        return undefined;
      }),
    );
    const user = userEvent.setup();
    renderApp('/registration', 'nurse');
    const before = mockDb().patients.length;
    await fillForm(user, '0933444555', '1975-01-02');
    await user.click(screen.getByRole('button', { name: 'Đăng ký' }));
    await waitFor(() => expect(keys).toHaveLength(1));
    await user.click(await screen.findByRole('button', { name: 'Đăng ký' }));
    expect(await screen.findByRole('link', { name: 'Mở hồ sơ' })).toBeInTheDocument();
    expect(keys[1]).toBe(keys[0]);
    expect(mockDb().patients).toHaveLength(before + 1);
  });

  it('validates the override reason like C3 (10 to 200 printable ASCII characters)', () => {
    expect(validateOverrideReason('   ')).toBe('profile.errRequired');
    expect(validateOverrideReason('too short')).toBe('profile.overrideReasonLength');
    expect(validateOverrideReason('x'.repeat(201))).toBe('profile.overrideReasonLength');
    expect(validateOverrideReason('Đã kiểm tra CCCD')).toBe('profile.overrideReasonAscii');
    expect(validateOverrideReason('Checked ID card in person')).toBeUndefined();
  });

  it('is not available to a patient', async () => {
    renderApp('/registration', 'patient');
    expect(await screen.findByText('Bạn không có quyền xem trang này.')).toBeInTheDocument();
  });
});
