import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { nextPageToken } from '@/api/scheduling';
import { vnDay, vnTime } from '@/api/vnTime';
import { resetMockDb } from '@/mocks/handlers';
import { renderApp } from '@/test/render';

// Wednesday 04/11/2026 09:00 system time: matches seed dates in createDb().
beforeEach(() => {
  vi.useFakeTimers({ toFake: ['Date'] });
  vi.setSystemTime(new Date(2026, 10, 4, 9, 0, 0));
  resetMockDb();
});
afterEach(() => {
  vi.useRealTimers();
});

describe('Vietnam time helpers', () => {
  it('shows an instant in UTC+7 whatever the browser zone is', () => {
    expect(vnTime('2026-11-05T01:30:00Z')).toBe('08:30');
    expect(vnDay('2026-11-05T18:00:00Z')).toBe('2026-11-06');
  });

  it('reads the page token of the next link', () => {
    const bundle = {
      resourceType: 'Bundle' as const,
      type: 'searchset' as const,
      link: [{ relation: 'next', url: 'https://x.example/fhir/Slot?status=free&_page_token=abc%3D' }],
    };
    expect(nextPageToken(bundle)).toBe('abc=');
    expect(nextPageToken({ ...bundle, link: [] })).toBeUndefined();
  });
});

describe('slot search screen (single-day grouped by doctor)', () => {
  it('lists all free slots of the selected day grouped by doctor and filters by doctor without "Xem thêm"', async () => {
    const user = userEvent.setup();
    renderApp('/slots', 'patient');

    expect(await screen.findByText('Chọn chuyên khoa để tìm.')).toBeInTheDocument();
    await user.click(screen.getByRole('textbox', { name: 'Chuyên khoa' }));
    await user.click(await screen.findByRole('option', { name: /Tim mạch/i }));

    // Both Cardiology doctors appear with their own cards on Thursday 05/11/2026, zero "Xem thêm" pagination needed
    expect((await screen.findAllByText('BS. Lê Minh Quân')).length).toBeGreaterThan(0);
    expect(screen.getAllByText('BS. Phạm Thu Trang').length).toBeGreaterThan(0);
    expect(screen.queryByRole('button', { name: 'Xem thêm' })).not.toBeInTheDocument();
    expect((await screen.findAllByRole('listitem')).length).toBeGreaterThan(0);

    // Filter by BS. Lê Minh Quân -> BS. Phạm Thu Trang's card disappears
    await user.click(screen.getByRole('textbox', { name: 'Bác sĩ' }));
    await user.click(await screen.findByRole('option', { name: 'BS. Lê Minh Quân' }));
    await waitFor(() => expect(screen.queryByRole('list', { name: /BS\. Phạm Thu Trang/ })).not.toBeInTheDocument());
    expect(screen.getAllByRole('list', { name: /BS\. Lê Minh Quân/ }).length).toBeGreaterThan(0);
  });

  /** Opens the single-day picker, moves to December 2026 and returns the button of a December day. */
  async function decemberDay(user: ReturnType<typeof userEvent.setup>, day: number) {
    await user.click(await screen.findByRole('button', { name: /^Ngày khám/ }));
    const dialog = await screen.findByRole('dialog');
    await user.click(dialog.querySelector<HTMLButtonElement>('[data-direction="next"]')!);
    await within(dialog).findByText(/12\/2026|tháng 12|December/i);
    const buttons = within(dialog)
      .getAllByRole('button')
      .filter((b) => b.textContent === String(day) && !b.hasAttribute('data-outside'));
    expect(buttons).toHaveLength(1);
    return buttons[0]!;
  }

  it('limits a patient to today + 30 days (the server cap)', async () => {
    const user = userEvent.setup();
    renderApp('/slots', 'patient');
    // Today is 04/11/2026: 04/12 is the last day a patient can pick.
    expect(await decemberDay(user, 4)).not.toHaveAttribute('data-disabled');
    expect(await decemberDay(user, 5)).toHaveAttribute('data-disabled');
  });

  it('leaves the date open for staff', async () => {
    const user = userEvent.setup();
    renderApp('/slots', 'nurse');
    expect(await decemberDay(user, 5)).not.toHaveAttribute('data-disabled');
  });

  it('starts the default date on tomorrow in the Vietnam day, not the browser day', async () => {
    // 18:30 UTC on 04/11 is already 05/11 01:30 in Vietnam, so tomorrow in Vietnam is 06/11/2026.
    vi.setSystemTime(new Date('2026-11-04T18:30:00Z'));
    renderApp('/slots', 'patient');
    expect(await screen.findByRole('button', { name: /^Ngày khám/ })).toHaveTextContent('06/11/2026');
  });
});
