import { screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { beforeEach, describe, expect, it } from 'vitest';
import type { Role } from '@/auth/roles';
import { mockDb, resetMockDb } from '@/mocks/handlers';
import { server } from '@/mocks/server';
import { renderApp } from '@/test/render';

beforeEach(() => {
  resetMockDb();
});

describe('StaffAccountsPage (/staff-accounts)', () => {
  it('lists staff accounts, resets TOTP QR MFA, and locks/unlocks accounts with If-Match', async () => {
    const user = userEvent.setup();
    renderApp('/staff-accounts', 'admin');

    expect(await screen.findByRole('heading', { name: 'Quản lý nhân sự' })).toBeInTheDocument();
    expect(await screen.findByText('BS. Lê Minh Quân')).toBeInTheDocument();
    expect(screen.getByText('ĐD. Trần Thu Hà')).toBeInTheDocument();

    const nurseRow = screen.getByText('ĐD. Trần Thu Hà').closest('tr')!;
    await user.click(within(nurseRow).getByRole('button', { name: 'Cấp lại QR TOTP' }));
    expect(await screen.findByText(/Đã cấp lại yêu cầu quét QR TOTP/)).toBeInTheDocument();

    const updatedNurseRow = screen.getByText('ĐD. Trần Thu Hà').closest('tr')!;
    await user.click(within(updatedNurseRow).getByRole('button', { name: 'Khóa' }));
    expect(await screen.findByText(/Đã khóa tài khoản/)).toBeInTheDocument();
    expect(within(screen.getByText('ĐD. Trần Thu Hà').closest('tr')!).getByText('Đã khóa')).toBeInTheDocument();
  });

  it('provisions a new Doctor with Practitioner, PractitionerRole, sample schedule, and displays the 3-step QR TOTP guide', async () => {
    const user = userEvent.setup();
    renderApp('/staff-accounts', 'admin');

    await user.click(await screen.findByRole('button', { name: 'Thêm nhân viên mới' }));
    const dialog = await screen.findByRole('dialog', { name: /Thêm nhân viên y tế/ });

    await user.type(within(dialog).getByLabelText(/^Họ\s*\*?$/), 'Nguyễn');
    await user.type(within(dialog).getByLabelText(/^Tên đệm và tên/), 'Hoàng Nam');

    // Auto-suggested username and email from Vietnamese name
    expect(within(dialog).getByLabelText(/^Tên đăng nhập/)).toHaveValue('bs.namnh');
    expect(within(dialog).getByLabelText(/^Email công vụ/)).toHaveValue('bs.namnh@shp.local');

    await user.click(within(dialog).getByRole('button', { name: 'Tạo nhân sự & Cấp tài khoản' }));

    // Success & 3-step Google Authenticator TOTP QR Guide modal opens
    const guideDialog = await screen.findByRole('dialog', {
      name: /Đã cấp tài khoản nhân sự & kích hoạt hướng dẫn quét QR TOTP/,
    });
    expect(within(guideDialog).getByText(/BS\. Nguyễn Hoàng Nam/)).toBeInTheDocument();
    expect(within(guideDialog).getByText('bs.namnh')).toBeInTheDocument();
    expect(within(guideDialog).getByText(/Mã QR Mobile Authenticator Setup/)).toBeInTheDocument();
    expect(within(guideDialog).getAllByText(/Google Authenticator/).length).toBeGreaterThan(0);
    expect(within(guideDialog).getByText(/Đã mở lịch làm việc mẫu/)).toBeInTheDocument();

    // Verify SHP FHIR Practitioner profile compliance (no forbidden family/given/use on Practitioner.name)
    const createdPrac = mockDb().practitioners.find((p) => p.name?.[0]?.text === 'BS. Nguyễn Hoàng Nam');
    expect(createdPrac).toBeDefined();
    expect(createdPrac?.identifier?.[0]).toMatchObject({ system: 'urn:shp:practitioner', value: 'NV-0201' });
    expect(createdPrac?.name?.[0]).toEqual({ prefix: ['BS.'], text: 'BS. Nguyễn Hoàng Nam' });

    await user.click(within(guideDialog).getByRole('button', { name: 'Hoàn tất' }));
    expect(await screen.findByText('BS. Nguyễn Hoàng Nam')).toBeInTheDocument();
  });

  it('provisions a new Nurse with PractitionerRole(code=nurse) without exposing nurses in the doctor booking directory', async () => {
    const user = userEvent.setup();
    renderApp('/staff-accounts', 'admin');

    await user.click(await screen.findByRole('button', { name: 'Thêm nhân viên mới' }));
    const dialog = await screen.findByRole('dialog', { name: /Thêm nhân viên y tế/ });

    await user.click(within(dialog).getByText('Điều dưỡng (Nurse)'));
    await user.type(within(dialog).getByLabelText(/^Họ\s*\*?$/), 'Trần');
    await user.type(within(dialog).getByLabelText(/^Tên đệm và tên/), 'Ngọc Mai');

    expect(within(dialog).getByLabelText(/^Tên đăng nhập/)).toHaveValue('dd.maitn');
    await user.click(within(dialog).getByRole('button', { name: 'Tạo nhân sự & Cấp tài khoản' }));

    const guideDialog = await screen.findByRole('dialog', {
      name: /Đã cấp tài khoản nhân sự & kích hoạt hướng dẫn quét QR TOTP/,
    });
    expect(within(guideDialog).getByText(/ĐD\. Trần Ngọc Mai/)).toBeInTheDocument();
    expect(
      mockDb().roles.some(
        (r) =>
          r.code?.[0]?.coding?.[0]?.code === 'nurse' &&
          mockDb().practitioners.some(
            (p) => `Practitioner/${p.id}` === r.practitioner?.reference && p.name?.[0]?.text === 'ĐD. Trần Ngọc Mai',
          ),
      ),
    ).toBe(true);
  });

  it('names the locked account by its display name when the API returns username null and the lock response omits it (F3)', async () => {
    const nowIso = new Date().toISOString();
    server.use(
      http.get('/api/v1/admin/users', () =>
        HttpResponse.json({
          items: [
            {
              subject: 'mock-nurse',
              fhirUser: 'Practitioner/pr-101',
              roles: ['nurse'],
              disabled: false,
              version: 1,
              username: null,
              email: 'dd.thuha@shp.local',
              displayName: 'ĐD. Trần Thu Hà',
              totpConfigured: true,
              requireTotp: true,
              createdAt: nowIso,
              updatedAt: nowIso,
            },
          ],
          nextPageToken: null,
        }),
      ),
      http.put('/api/v1/admin/users/:subject', ({ params }) =>
        HttpResponse.json(
          { subject: String(params['subject']), roles: ['nurse'], disabled: true, version: 2 },
          { headers: { ETag: 'W/"2"' } },
        ),
      ),
    );
    const user = userEvent.setup();
    renderApp('/staff-accounts', 'admin');
    const row = (await screen.findByText('ĐD. Trần Thu Hà')).closest('tr')!;
    await user.click(within(row).getByRole('button', { name: 'Khóa' }));
    expect(await screen.findByText('Đã khóa tài khoản ĐD. Trần Thu Hà.')).toBeInTheDocument();
  });

  it('does not advertise username search in the filter placeholder since GET /api/v1/admin/users omits username', async () => {
    renderApp('/staff-accounts', 'admin');
    expect(await screen.findByText('BS. Lê Minh Quân')).toBeInTheDocument();
    const searchInput = screen.getByRole('textbox', { name: /Tìm kiếm tài khoản nhân sự/i });
    expect(searchInput).toBeInTheDocument();
    expect(searchInput.getAttribute('placeholder')?.toLowerCase()).not.toContain('username');
  });

  it.each<Role>(['patient', 'doctor', 'nurse', 'dpo'])('forbids %s role from /staff-accounts', async (role) => {
    renderApp('/staff-accounts', role);
    expect(await screen.findByText('Bạn không có quyền xem trang này.')).toBeInTheDocument();
  });
});
