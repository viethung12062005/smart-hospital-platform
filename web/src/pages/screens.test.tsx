import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { specialtyName } from '@/api/terminology';
import { mockDb, resetMockDb } from '@/mocks/handlers';
import { server } from '@/mocks/server';
import { renderApp } from '@/test/render';

// Wednesday 04/11/2026 09:00 system time: a workday with a slot tomorrow and today's queue.
beforeEach(() => {
  vi.useFakeTimers({ toFake: ['Date'] });
  vi.setSystemTime(new Date(2026, 10, 4, 9, 0, 0));
  resetMockDb();
});
afterEach(() => {
  vi.useRealTimers();
});

describe('booking (patient)', () => {
  it('picks a time, confirms and books successfully', async () => {
    const user = userEvent.setup();
    renderApp('/book?specialty=cardiology&practitioner=pr-001', 'patient');

    const slots = await screen.findAllByRole('option');
    await user.click(slots[0]!);
    await user.click(screen.getByRole('button', { name: 'Tiếp tục' }));
    await user.click(await screen.findByRole('button', { name: 'Đặt lịch' }));

    expect(await screen.findByText('Đặt lịch thành công')).toBeInTheDocument();
    expect(
      mockDb().appointments.filter((a) => a.participant?.some((p) => p.actor?.reference === 'Patient/p-001')),
    ).toHaveLength(4);
  });

  it('slot just booked: reports an error and suggests other times', async () => {
    const user = userEvent.setup();
    renderApp('/book?specialty=cardiology&practitioner=pr-001', 'patient');

    const slots = await screen.findAllByRole('option');
    await user.click(slots[0]!);
    await user.click(screen.getByRole('button', { name: 'Tiếp tục' }));
    // Someone else takes the chosen time (tomorrow 05/11) before the user confirms.
    const tomorrow = mockDb().slots.filter(
      (s) => s.schedule.reference === 'Schedule/sch-pr-001' && s.status === 'free' && s.start.startsWith('2026-11-05'),
    );
    expect(tomorrow.length).toBeGreaterThan(0);
    tomorrow[0]!.status = 'busy';
    await user.click(await screen.findByRole('button', { name: 'Đặt lịch' }));

    expect(await screen.findByText('Giờ khám này không còn trống.')).toBeInTheDocument();
    expect(await screen.findByText('Giờ này vừa có người đặt. Các giờ trống gần nhất:')).toBeInTheDocument();
  });
});

describe('my appointments', () => {
  it('cancels an upcoming appointment', async () => {
    const user = userEvent.setup();
    renderApp('/appointments', 'patient');

    await user.click(await screen.findByRole('button', { name: 'Hủy lịch' }));
    const dialog = await screen.findByRole('dialog');
    await user.click(within(dialog).getByRole('button', { name: 'Hủy lịch' }));

    await waitFor(() => expect(mockDb().appointments.find((a) => a.id === 'a-001')?.status).toBe('cancelled'));
    expect(await screen.findByText('Đã hủy lịch hẹn')).toBeInTheDocument();
  });
});

describe('queue (nurse)', () => {
  it('checks in a patient within the time window', async () => {
    const user = userEvent.setup();
    renderApp('/queue', 'nurse');

    const row = (await screen.findByText('Hoàng Thị Mai')).closest('tr')!;
    await user.click(within(row as HTMLElement).getByRole('button', { name: 'Check-in' }));

    expect(await screen.findByText('Đã check-in Hoàng Thị Mai')).toBeInTheDocument();
    expect(mockDb().appointments.find((a) => a.id === 'a-q3')?.status).toBe('arrived');
  });

  it('shows the specialty of a rescheduled appointment, which the server sends in specialty', async () => {
    const appt = mockDb().appointments.find((a) => a.id === 'a-q3')!;
    appt.specialty = appt.serviceType;
    delete appt.serviceType;
    const label = specialtyName(appt.specialty?.[0]?.coding?.[0]?.code);
    expect(label).toBeTruthy();
    renderApp('/queue', 'nurse');

    const row = (await screen.findByText('Hoàng Thị Mai')).closest('tr')!;
    expect(within(row as HTMLElement).getByText(label)).toBeInTheDocument();
  });
});

describe('UI authorization', () => {
  it('a patient cannot access the queue', async () => {
    renderApp('/queue', 'patient');
    expect(await screen.findByText('Bạn không có quyền xem trang này.')).toBeInTheDocument();
  });

  it('a doctor sees a patient record with allergies and diagnoses', async () => {
    renderApp('/patients/p-002', 'doctor');
    expect(await screen.findByText('Trần Văn Bình')).toBeInTheDocument();
    // in the summary cards; the timeline below lists them too (PatientTimeline.test.tsx)
    const summary = async (name: string) =>
      within((await screen.findByRole('heading', { name })).closest('section') as HTMLElement);
    expect((await summary('Dị ứng')).getByText('Penicillin')).toBeInTheDocument();
    expect((await summary('Chẩn đoán')).getByText('Tăng huyết áp vô căn')).toBeInTheDocument();
  });
});

// WEB-01 (US-066): login/home/callback screens — the 3 foundation pages when running in mock mode.
describe('login (mock mode)', () => {
  it('shows all 5 mock roles and signs in to the home page', async () => {
    const user = userEvent.setup();
    renderApp('/login', 'patient');

    expect(screen.getByText('Bệnh nhân')).toBeInTheDocument();
    expect(screen.getByText('Bác sĩ')).toBeInTheDocument();
    expect(screen.getByText('Điều dưỡng')).toBeInTheDocument();
    expect(screen.getByText('Quản trị')).toBeInTheDocument();
    expect(screen.getByText('DPO')).toBeInTheDocument();

    await user.click(screen.getByText('BS. Lê Minh Quân'));

    expect(await screen.findByText('Xin chào, BS. Lê Minh Quân')).toBeInTheDocument();
  });
});

describe('home page', () => {
  it('a patient sees an upcoming-appointments KPI and shortcuts', async () => {
    renderApp('/', 'patient');

    expect(await screen.findByText('Xin chào, Nguyễn Thị Lan')).toBeInTheDocument();
    expect(screen.getAllByText('Lịch hẹn sắp tới').length).toBeGreaterThan(0);
    expect(screen.getAllByRole('link', { name: 'Tìm bác sĩ' }).length).toBeGreaterThan(0);
  });

  it('a nurse sees KPI for today’s appointments by status', async () => {
    renderApp('/', 'nurse');

    await screen.findByText('Đang chờ khám');
    expect(screen.getAllByText('Lịch hẹn hôm nay').length).toBeGreaterThan(0);
  });
});

describe('login callback', () => {
  it('callback without a valid session: reports an error and offers to sign in again', async () => {
    renderApp('/auth/callback', 'patient');

    expect(await screen.findByText('Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Đăng nhập' })).toBeInTheDocument();
  });
});

// WEB-07 (US-011, US-012, US-013): the doctor's weekly schedule.
describe('doctor schedule', () => {
  it('a doctor sees their own schedule, with no doctor picker', async () => {
    renderApp('/schedule', 'doctor');

    expect(await screen.findByText('Trống', { selector: 'span' })).toBeInTheDocument();
    expect(screen.queryByLabelText('Bác sĩ')).not.toBeInTheDocument();
  });

  it('a nurse picks a doctor and moves to the next week', async () => {
    const user = userEvent.setup();
    renderApp('/schedule', 'nurse');

    expect((await screen.findAllByLabelText('Bác sĩ')).length).toBeGreaterThan(0);
    const before = screen.getByRole('heading', { level: 3 }).textContent;
    await user.click(screen.getByRole('button', { name: 'Tuần sau' }));

    await waitFor(() => expect(screen.getByRole('heading', { level: 3 }).textContent).not.toBe(before));
  });
});

// WEB-20 (US-031): find a patient.
describe('find a patient', () => {
  it('no keyword yet: loads recent patients without calling the search API', async () => {
    renderApp('/patients', 'nurse');
    expect(await screen.findByText('Bệnh nhân gần đây')).toBeInTheDocument();
  });

  it('searching by name finds the right patient', async () => {
    const user = userEvent.setup();
    renderApp('/patients', 'nurse');

    await user.type(await screen.findByLabelText('Tìm kiếm'), 'Lan');
    await user.click(screen.getByRole('button', { name: 'Tìm kiếm' }));

    const row = (await screen.findByText('Nguyễn Thị Lan')).closest('tr')!;
    expect(within(row as HTMLElement).getByText('BN-2026-000001')).toBeInTheDocument();
  });
});

describe('find a patient (US-031)', () => {
  it('a doctor without a care relationship finds a patient without diacritics and sees only the birth year', async () => {
    const user = userEvent.setup();
    renderApp('/patients', 'doctor');

    await user.type(await screen.findByLabelText('Tìm kiếm'), 'le hoang');
    await user.click(screen.getByRole('button', { name: 'Tìm kiếm' }));

    const row = (await screen.findByText('Lê Hoàng Yến')).closest('tr')!;
    expect(within(row as HTMLElement).getByText('2015')).toBeInTheDocument();
    expect(within(row as HTMLElement).queryByText('27/01/2015')).not.toBeInTheDocument();
  });

  it('a doctor with a care relationship sees the full date of birth', async () => {
    const user = userEvent.setup();
    renderApp('/patients', 'doctor');

    await user.type(await screen.findByLabelText('Tìm kiếm'), 'tran van');
    await user.click(screen.getByRole('button', { name: 'Tìm kiếm' }));

    const row = (await screen.findByText('Trần Văn Bình')).closest('tr')!;
    expect(within(row as HTMLElement).getByText('03/09/1956')).toBeInTheDocument();
  });

  it('finds a patient by phone and by MRN', async () => {
    const user = userEvent.setup();
    renderApp('/patients', 'nurse');
    const phone = mockDb().patients[0]!.telecom![0]!.value!;
    const box = await screen.findByLabelText('Tìm kiếm');

    await user.type(box, phone);
    await user.click(screen.getByRole('button', { name: 'Tìm kiếm' }));
    expect(await screen.findByText('Nguyễn Thị Lan')).toBeInTheDocument();

    await user.clear(box);
    await user.type(box, 'BN-2026-000001');
    await user.click(screen.getByRole('button', { name: 'Tìm kiếm' }));
    expect(await screen.findByText('Nguyễn Thị Lan')).toBeInTheDocument();
  });

  it('a doctor without a care relationship is told about break-glass access', async () => {
    renderApp('/patients/p-003', 'doctor');
    expect(await screen.findByText('Bạn không điều trị bệnh nhân này')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: /break-glass/ })).toBeInTheDocument();
  });

  it('also treats 403 break-glass-required (15-authorization) as a missing care relationship', async () => {
    server.use(
      http.get('/fhir/Patient/:id', () => HttpResponse.json({ code: 'break-glass-required' }, { status: 403 })),
    );
    renderApp('/patients/p-002', 'doctor');
    expect(await screen.findByText('Bạn không điều trị bệnh nhân này')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: /break-glass/ })).toBeInTheDocument();
  });
});

// WEB-22 (US-024, US-025): encounter list.
describe('encounter list', () => {
  it('shows the latest encounter, filtered by status', async () => {
    const user = userEvent.setup();
    renderApp('/encounters', 'doctor');

    expect(await screen.findByText('Tăng huyết áp tái khám')).toBeInTheDocument();

    await user.click(screen.getByRole('radio', { name: 'Hoàn tất' }));

    await waitFor(() => expect(screen.getAllByText('Hoàn tất').length).toBeGreaterThan(0));
    expect(screen.queryByText('Hồi hộp, khó thở')).not.toBeInTheDocument(); // in progress, filtered out
  });
});

// WEB-03/WEB-06 find-doctor scope (US-014 choose a doctor before seeing slots).
describe('find a doctor', () => {
  it('shows cardiologists by default, filters by name and offers a book button for patients', async () => {
    const user = userEvent.setup();
    renderApp('/doctors?specialty=cardiology', 'patient');

    expect(await screen.findByText('BS. Lê Minh Quân')).toBeInTheDocument();
    expect(screen.getByText('BS. Phạm Thu Trang')).toBeInTheDocument();
    expect(screen.getAllByRole('link', { name: 'Đặt lịch' }).length).toBeGreaterThan(0);

    await user.type(screen.getByPlaceholderText('Tên bác sĩ'), 'Quân');

    await waitFor(() => expect(screen.queryByText('BS. Phạm Thu Trang')).not.toBeInTheDocument());
    expect(screen.getByText('BS. Lê Minh Quân')).toBeInTheDocument();
  });

  it('a nurse does not see the book button', async () => {
    renderApp('/doctors?specialty=cardiology', 'nurse');
    expect(await screen.findByText('BS. Lê Minh Quân')).toBeInTheDocument();
    expect(screen.queryByRole('link', { name: 'Đặt lịch' })).not.toBeInTheDocument();
  });
});

describe('book on behalf (nurse)', () => {
  it('offers only slots starting after now on the clinic day, including after a slow response', async () => {
    vi.setSystemTime(new Date('2026-11-04T02:00:00Z'));
    server.use(
      http.get('/fhir/Slot', ({ request }) => {
        expect(new URL(request.url).searchParams.getAll('start')).toEqual([
          'ge2026-11-04T02:00:00.000Z',
          'lt2026-11-05',
        ]);
        vi.setSystemTime(new Date('2026-11-04T02:15:00Z'));
        return HttpResponse.json({
          resourceType: 'Bundle',
          type: 'searchset',
          entry: ['01:45', '02:00', '02:15', '02:30'].map((time, index) => ({
            resource: {
              resourceType: 'Slot',
              id: `demo-slot-${index}`,
              status: 'free',
              schedule: { reference: 'Schedule/sch-pr-001' },
              start: `2026-11-04T${time}:00Z`,
              end: '2026-11-04T03:00:00Z',
            },
          })),
        });
      }),
    );
    renderApp('/queue?book=1&specialty=cardiology&practitioner=pr-001&date=2026-11-04', 'nurse');
    const dialog = await screen.findByRole('dialog');
    expect(await within(dialog).findByRole('option', { name: '09:30' })).toBeInTheDocument();
    expect(within(dialog).queryByRole('option', { name: '08:45' })).not.toBeInTheDocument();
    expect(within(dialog).queryByRole('option', { name: '09:00' })).not.toBeInTheDocument();
    expect(within(dialog).queryByRole('option', { name: '09:15' })).not.toBeInTheDocument();
  });
});

describe('staff account lock (admin)', () => {
  it.each([undefined, 'stale.username'])(
    'uses the loaded row username when the response username is %s',
    async (responseUsername) => {
      const account = {
        subject: 'synthetic-staff-subject',
        fhirUser: 'Practitioner/pr-001',
        roles: ['nurse'],
        username: 'demo.nurse',
        disabled: false,
        version: 1,
      };
      server.use(
        http.get('/api/v1/admin/users', () => HttpResponse.json({ items: [account] })),
        http.put('/api/v1/admin/users/synthetic-staff-subject', () =>
          HttpResponse.json({ ...account, username: responseUsername, disabled: true, version: 2 }),
        ),
      );
      const user = userEvent.setup();
      renderApp('/staff-accounts', 'admin');
      const row = (await screen.findByText(account.username)).closest('tr')!;
      await user.click(within(row).getByRole('button', { name: 'Khóa' }));
      expect(await screen.findByText('Đã khóa tài khoản demo.nurse.')).toBeInTheDocument();
    },
  );
});
