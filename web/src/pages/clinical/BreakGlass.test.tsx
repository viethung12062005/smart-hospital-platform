import { cleanup, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { delay, http, HttpResponse } from 'msw';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import * as session from '@/auth/session';
import { mockDb, resetMockDb } from '@/mocks/handlers';
import { server } from '@/mocks/server';
import { renderApp } from '@/test/render';
import { clearBreakGlassSessions, dropBreakGlassMemory, formatRemaining } from './breakGlassSessions';

const REASON = 'Bệnh nhân bất tỉnh tại khoa cấp cứu, không có người nhà đi cùng';

const WRITE_ACTIONS = ['Lưu', 'Lưu sinh hiệu', 'Thêm chẩn đoán', 'Thêm dị ứng', 'Kết thúc khám', 'Bắt đầu khám'];

/** A visit of the patient the doctor does not treat. */
function addVisit() {
  mockDb().encounters.push({
    resourceType: 'Encounter',
    id: 'e-bg',
    meta: { versionId: '1' },
    status: 'in-progress',
    class: { system: 'http://terminology.hl7.org/CodeSystem/v3-ActCode', code: 'AMB' },
    subject: { reference: 'Patient/p-003' },
    participant: [{ individual: { reference: 'Practitioner/pr-001' } }],
    period: { start: new Date().toISOString() },
    reasonCode: [{ text: 'Ngất tại nhà' }],
  });
}

beforeEach(() => {
  resetMockDb();
  clearBreakGlassSessions();
});
afterEach(() => {
  vi.useRealTimers();
  vi.restoreAllMocks();
  clearBreakGlassSessions();
});

async function openDialog(user: ReturnType<typeof userEvent.setup>) {
  renderApp('/patients/p-003', 'doctor');
  await user.click(await screen.findByRole('button', { name: 'Truy cập khẩn cấp (break-glass)' }));
  return screen.findByRole('dialog');
}

/** Open a session through the dialog and wait until it has closed. */
async function startSession(user: ReturnType<typeof userEvent.setup>) {
  const dialog = await openDialog(user);
  await user.type(within(dialog).getByLabelText(/Lý do truy cập khẩn cấp/), REASON);
  await user.click(within(dialog).getByRole('button', { name: 'Mở truy cập khẩn cấp' }));
  // the dialog's closing transition and the refetch of the record can be slow when the whole suite runs in parallel
  await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument(), { timeout: 10_000 });
  return screen.findByRole('region', { name: 'Truy cập khẩn cấp' }, { timeout: 10_000 });
}

/** sessionStorage that refuses every read, write and removal (blocked storage, full quota). */
function breakSessionStorage() {
  for (const method of ['getItem', 'setItem', 'removeItem'] as const) {
    const original = Storage.prototype[method] as (this: Storage, ...args: string[]) => unknown;
    vi.spyOn(Storage.prototype, method).mockImplementation(function (this: Storage, ...args: string[]) {
      if (this === window.sessionStorage) throw new DOMException('blocked', 'SecurityError');
      return original.apply(this, args) as never;
    });
  }
}

/** Sign out through the user menu of the app shell. */
async function signOut(user: ReturnType<typeof userEvent.setup>) {
  await user.click(document.querySelector('button[aria-haspopup="menu"]') as HTMLElement);
  await user.click(await screen.findByRole('menuitem', { name: 'Đăng xuất' }));
}

describe('break-glass flow (WEB-24, C20)', () => {
  it('needs a reason of at least 20 characters before the session can start', async () => {
    const user = userEvent.setup();
    const dialog = await openDialog(user);
    const start = within(dialog).getByRole('button', { name: 'Mở truy cập khẩn cấp' });
    expect(start).toBeDisabled();

    await user.type(within(dialog).getByLabelText(/Lý do truy cập khẩn cấp/), 'Cấp cứu');
    expect(within(dialog).getByText('Lý do cần ít nhất 20 ký tự.')).toBeInTheDocument();
    expect(within(dialog).getByText('7/500 ký tự')).toBeInTheDocument();
    expect(start).toBeDisabled();
  });

  it('opens the record read-only with a countdown banner that stays for the whole session', async () => {
    const user = userEvent.setup();
    const banner = await startSession(user);

    // the refused record opens, under the banner
    expect(banner).toHaveTextContent(/Đang truy cập khẩn cấp: còn (60:00|59:5\d)/);
    expect(banner).toHaveTextContent('Hồ sơ chỉ đọc');
    expect(await screen.findByText(/Hoàng Yến/)).toBeInTheDocument();
    expect(screen.queryByText('Bạn không điều trị bệnh nhân này')).not.toBeInTheDocument();

    // leaving the screen and coming back keeps the banner: it lasts as long as the session
    cleanup();
    renderApp('/patients/p-003', 'doctor');
    expect(await screen.findByRole('region', { name: 'Truy cập khẩn cấp' })).toHaveTextContent(
      /Đang truy cập khẩn cấp: còn/,
    );
  });

  it('shows the server refusal and keeps the dialog open', async () => {
    server.use(
      http.post('/api/v1/clinical/break-glass', () =>
        HttpResponse.json(
          { code: 'invalid-state-transition', detail: 'Phiên truy cập khẩn cấp vẫn còn hiệu lực.' },
          { status: 409, headers: { 'Content-Type': 'application/problem+json' } },
        ),
      ),
    );
    const user = userEvent.setup();
    const dialog = await openDialog(user);
    await user.type(within(dialog).getByLabelText(/Lý do truy cập khẩn cấp/), REASON);
    await user.click(within(dialog).getByRole('button', { name: 'Mở truy cập khẩn cấp' }));
    expect(await within(dialog).findByText('Phiên truy cập khẩn cấp vẫn còn hiệu lực.')).toBeInTheDocument();
    expect(screen.queryByRole('region', { name: 'Truy cập khẩn cấp' })).not.toBeInTheDocument();
  });

  it('when the session ends the banner goes and the record closes again', async () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    const user = userEvent.setup();
    await startSession(user);
    await screen.findByText(/Hoàng Yến/);

    vi.setSystemTime(Date.now() + 61 * 60_000);
    await waitFor(() => expect(screen.queryByRole('region', { name: 'Truy cập khẩn cấp' })).not.toBeInTheDocument(), {
      timeout: 3000,
    });
    expect(await screen.findByText('Bạn không điều trị bệnh nhân này')).toBeInTheDocument();
  });

  it.each([
    ['is refused', () => HttpResponse.json({ resourceType: 'OperationOutcome' }, { status: 403 })],
    ['has not answered yet', () => delay('infinite')],
  ])('at expiry hides the encounter read in the session while the new read %s', async (_, answer) => {
    vi.useFakeTimers({ toFake: ['Date'] });
    addVisit();
    const user = userEvent.setup();
    await startSession(user);
    cleanup();
    renderApp('/encounters/e-bg', 'doctor');
    expect(await screen.findByDisplayValue('Ngất tại nhà')).toBeInTheDocument();

    server.use(http.get('/fhir/Encounter/:id', async () => await answer()));
    vi.setSystemTime(Date.now() + 61 * 60_000);
    await waitFor(() => expect(screen.queryByDisplayValue('Ngất tại nhà')).not.toBeInTheDocument(), { timeout: 3000 });
    expect(screen.queryByText(/Hoàng Yến/)).not.toBeInTheDocument();
    for (const name of WRITE_ACTIONS) {
      expect(screen.queryByRole('button', { name })).not.toBeInTheDocument();
    }
    expect(sessionStorage.getItem('shp.breakGlass')).toBeNull();
  });

  it('keeps the countdown and the read-only state over a page reload, storing no reason or patient data', async () => {
    addVisit();
    const user = userEvent.setup();
    await startSession(user);
    cleanup();
    const saved = JSON.parse(sessionStorage.getItem('shp.breakGlass') ?? '{}') as Record<string, unknown>;
    expect(Object.keys(saved)).toEqual(['sub', 'sessions']);
    expect(saved['sessions']).toEqual({ 'p-003': expect.stringMatching(/^\d{4}-\d\d-\d\dT/) });

    dropBreakGlassMemory();
    renderApp('/encounters/e-bg', 'doctor');
    expect(await screen.findByRole('region', { name: 'Truy cập khẩn cấp' })).toHaveTextContent(/còn (60:00|59:\d\d)/);
    expect(await screen.findByLabelText('Bệnh sử, khám lâm sàng')).toHaveAttribute('readonly');
    expect(screen.queryByRole('button', { name: 'Kết thúc khám' })).not.toBeInTheDocument();
  });

  it("does not restore another user's session, and discards it", async () => {
    const expiresAt = new Date(Date.now() + 60_000).toISOString();
    sessionStorage.setItem('shp.breakGlass', JSON.stringify({ sub: 'someone-else', sessions: { 'p-003': expiresAt } }));
    renderApp('/patients/p-003', 'doctor');
    expect(await screen.findByText('Bạn không điều trị bệnh nhân này')).toBeInTheDocument();
    expect(screen.queryByRole('region', { name: 'Truy cập khẩn cấp' })).not.toBeInTheDocument();
    expect(sessionStorage.getItem('shp.breakGlass')).toBeNull();
  });

  it('forgets the session on sign-out', async () => {
    const user = userEvent.setup();
    await startSession(user);
    await signOut(user);
    await waitFor(() => expect(sessionStorage.getItem('shp.breakGlass')).toBeNull());
  });

  it('still starts a granted session when sessionStorage throws', async () => {
    breakSessionStorage();
    const user = userEvent.setup();
    expect(await startSession(user)).toHaveTextContent(/Đang truy cập khẩn cấp: còn/);
    expect(await screen.findByText(/Hoàng Yến/)).toBeInTheDocument();
  });

  it('still signs out when sessionStorage throws', async () => {
    const user = userEvent.setup();
    await startSession(user);
    const sessionSignOut = vi.spyOn(session, 'signOut');
    breakSessionStorage();
    await signOut(user);
    await waitFor(() => expect(sessionSignOut).toHaveBeenCalled());
  });

  it('on the encounter screen the banner shows and every write action is hidden (read-only session)', async () => {
    addVisit();
    const user = userEvent.setup();
    await startSession(user);
    cleanup();

    renderApp('/encounters/e-bg', 'doctor');
    expect(await screen.findByRole('region', { name: 'Truy cập khẩn cấp' })).toBeInTheDocument();
    expect(await screen.findByLabelText('Bệnh sử, khám lâm sàng')).toHaveAttribute('readonly');
    for (const name of WRITE_ACTIONS) {
      expect(screen.queryByRole('button', { name })).not.toBeInTheDocument();
    }
    expect(screen.queryByLabelText('Nhiệt độ (°C)')).not.toBeInTheDocument();
  });

  it('only a doctor is offered break-glass', async () => {
    renderApp('/patients/p-003', 'nurse');
    await screen.findByText(/Hoàng Yến/);
    expect(screen.queryByRole('button', { name: /break-glass/ })).not.toBeInTheDocument();
  });
});

describe('formatRemaining', () => {
  it('rounds up to whole seconds as mm:ss', () => {
    expect(formatRemaining(60 * 60_000)).toBe('60:00');
    expect(formatRemaining(61_001)).toBe('01:02');
    expect(formatRemaining(0)).toBe('00:00');
    expect(formatRemaining(-5)).toBe('00:00');
  });
});
