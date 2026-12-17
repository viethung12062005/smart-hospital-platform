import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { beforeEach, describe, expect, it } from 'vitest';
import type { TimelineItem, TimelinePage } from '@/api/clinical';
import { vnDayEnd, vnDayStart } from '@/api/vnTime';
import i18n from '@/i18n';
import { resetMockDb } from '@/mocks/handlers';
import { server } from '@/mocks/server';
import { renderApp } from '@/test/render';
import { timelineSummary, timelineTitle } from './timelineLabels';

const URL_PATTERN = '/api/v1/clinical/patients/:id/timeline';
const WARNING = 'Danh sách chưa đầy đủ: thiếu tài liệu';

beforeEach(() => {
  resetMockDb();
});

/** Answer C19 from a function and keep the query of every call. */
function serveTimeline(answer: (query: URLSearchParams, call: number) => TimelinePage | Response) {
  const calls: URLSearchParams[] = [];
  server.use(
    http.get(URL_PATTERN, ({ request }) => {
      const query = new URL(request.url).searchParams;
      calls.push(query);
      const a = answer(query, calls.length);
      return a instanceof Response ? a : HttpResponse.json(a);
    }),
  );
  return calls;
}

const note = (n: number, time: string): TimelineItem => ({
  time,
  type: 'condition',
  id: `c-${n}`,
  title: `Chẩn đoán số ${n}`,
  summary: 'active',
  ref: `Condition/c-${n}`,
});

const timelineCard = async () =>
  (await screen.findByRole('heading', { name: 'Dòng thời gian' })).closest('section') as HTMLElement;

describe('patient timeline (WEB-21, C19)', () => {
  it('lists visits, measurements, diagnoses, allergies and documents, newest first', async () => {
    renderApp('/patients/p-002', 'doctor');
    const card = within(await timelineCard());
    // a visit links to its screen, with the specialty in words, the status and the doctor C19 does not name
    const visit = (await card.findAllByRole('link', { name: 'Lần khám · Tim mạch' }))[0]!;
    expect(visit).toHaveAttribute('href', '/encounters/e-001');
    const row = within(visit.closest('li') as HTMLElement);
    expect(row.getByText(/Tăng huyết áp tái khám · BS\. Lê Minh Quân/)).toBeInTheDocument();
    expect(row.getByText('Hoàn tất')).toBeInTheDocument();

    expect(card.getByText(/Chỉ số · 36\.8 °C/)).toBeInTheDocument();
    expect(card.getByText('Kết quả xét nghiệm máu (mẫu)')).toBeInTheDocument();
    expect(card.getByText(/Dị ứng · Nguy hiểm cao/)).toBeInTheDocument();
    expect(card.queryByText(WARNING)).not.toBeInTheDocument();

    // the newer visit comes before the older document
    const rows = card.getAllByRole('listitem').map((li) => li.textContent ?? '');
    expect(rows.findIndex((r) => r.includes('Tăng huyết áp tái khám'))).toBeLessThan(
      rows.findIndex((r) => r.includes('Kết quả xét nghiệm máu')),
    );
  });

  it('warns that documents are missing when the server says partial, and the rest is still listed', async () => {
    const user = userEvent.setup();
    let down = true;
    serveTimeline(() => ({
      items: [note(1, '2026-11-20T02:15:00Z')],
      ...(down ? { partial: ['document'] } : {}),
    }));
    renderApp('/patients/p-002', 'doctor');

    expect(await screen.findByText(WARNING)).toBeInTheDocument();
    expect(screen.getByText('Chẩn đoán số 1')).toBeInTheDocument();

    // the document service is back: trying again removes the warning
    down = false;
    const alert = screen.getByText(WARNING).closest('[role="alert"]') as HTMLElement;
    await user.click(within(alert).getByRole('button', { name: 'Thử lại' }));
    await waitFor(() => expect(screen.queryByText(WARNING)).not.toBeInTheDocument());
    expect(screen.getByText('Chẩn đoán số 1')).toBeInTheDocument();
  });

  it('never says there is nothing when the documents could not be read', async () => {
    serveTimeline(() => ({ items: [], partial: ['document'] }));
    renderApp('/patients/p-002', 'doctor');
    const card = within(await timelineCard());
    expect(await card.findByText(WARNING)).toBeInTheDocument();
    expect(card.queryByText('Chưa có dữ liệu')).not.toBeInTheDocument();
  });

  it('loads the next page with the cursor and keeps the warning of any page', async () => {
    const user = userEvent.setup();
    const calls = serveTimeline((q) =>
      q.get('cursor') === 'CUR-2'
        ? { items: [note(2, '2026-11-01T02:15:00Z')], partial: ['document'] }
        : { items: [note(1, '2026-11-20T02:15:00Z')], nextCursor: 'CUR-2' },
    );
    renderApp('/patients/p-002', 'doctor');
    expect(await screen.findByText('Chẩn đoán số 1')).toBeInTheDocument();
    expect(screen.queryByText(WARNING)).not.toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Xem thêm' }));
    expect(await screen.findByText('Chẩn đoán số 2')).toBeInTheDocument();
    expect(screen.getByText('Chẩn đoán số 1')).toBeInTheDocument();
    expect(screen.getByText(WARNING)).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Xem thêm' })).not.toBeInTheDocument();
    expect(calls.map((c) => c.get('cursor'))).toEqual([null, 'CUR-2']);
  });

  it('filters by type on the server and clears the filter', async () => {
    const user = userEvent.setup();
    renderApp('/patients/p-002', 'doctor');
    const card = within(await timelineCard());
    await card.findByText('Kết quả xét nghiệm máu (mẫu)');

    await user.click(card.getByRole('checkbox', { name: 'Tài liệu' }));
    await waitFor(() => expect(card.queryByRole('link', { name: /Lần khám/ })).not.toBeInTheDocument());
    expect(await card.findByText('Điện tâm đồ (mẫu)')).toBeInTheDocument();
    expect(card.getAllByRole('listitem')).toHaveLength(2);

    await user.click(card.getByRole('button', { name: 'Bỏ lọc' }));
    expect((await card.findAllByRole('link', { name: /Lần khám/ })).length).toBeGreaterThan(0);
    expect(card.queryByRole('button', { name: 'Bỏ lọc' })).not.toBeInTheDocument();
  });

  it('sends the picked days as whole days in Vietnam time, and says when nothing matches', async () => {
    const user = userEvent.setup();
    const calls = serveTimeline((q) => (q.get('from') ? { items: [] } : { items: [note(1, '2026-11-20T02:15:00Z')] }));
    renderApp('/patients/p-002', 'doctor');
    const card = within(await timelineCard());
    await card.findByText('Chẩn đoán số 1');
    expect(calls[0]!.get('from')).toBeNull();
    expect(calls[0]!.get('types')).toBeNull();

    await user.click(card.getByLabelText('Khoảng thời gian'));
    const dialog = await screen.findByRole('dialog');
    const day = (n: string) =>
      within(dialog)
        .getAllByRole('button')
        .find((b) => b.textContent === n && !b.hasAttribute('data-outside'))!;
    await user.click(day('10'));
    await user.click(day('12'));

    expect(await card.findByText('Không có mục nào khớp bộ lọc.')).toBeInTheDocument();
    const last = calls.at(-1)!;
    // 00:00 on the 10th and the last millisecond of the 12th in Vietnam (UTC+7), whatever the browser zone is
    expect(last.get('from')).toMatch(/-09T17:00:00\.000Z$/);
    expect(last.get('to')).toMatch(/-12T16:59:59\.999Z$/);
  });

  it('shows the server error instead of an empty timeline', async () => {
    serveTimeline(() =>
      HttpResponse.json({ code: 'validation-failed', detail: 'Dữ liệu không hợp lệ.' }, { status: 400 }),
    );
    renderApp('/patients/p-002', 'doctor');
    const card = within(await timelineCard());
    expect(await card.findByText('Dữ liệu không hợp lệ.')).toBeInTheDocument();
    expect(card.queryByText('Chưa có dữ liệu')).not.toBeInTheDocument();
  });

  it('is not requested for a patient the doctor may not open', async () => {
    const calls = serveTimeline(() => ({ items: [] }));
    renderApp('/patients/p-003', 'doctor');
    await screen.findByText('Bạn không điều trị bệnh nhân này');
    expect(calls).toHaveLength(0);
  });
});

describe('timeline labels', () => {
  const t = i18n.getFixedT('vi');
  const item = (i: Partial<TimelineItem>): TimelineItem => ({
    time: '2026-11-20T02:15:00Z',
    type: 'observation',
    id: 'x',
    ref: 'Observation/x',
    ...i,
  });

  it('turns the codes the server sends into words', () => {
    expect(timelineTitle(item({ type: 'encounter', title: 'Visit: cardiology' }), t)).toBe('Lần khám · Tim mạch');
    expect(timelineTitle(item({ type: 'encounter', title: 'Visit' }), t)).toBe('Lần khám');
    // a vital sign recorded on the encounter screen has no display: C19 sends its LOINC code
    expect(timelineTitle(item({ title: '8310-5' }), t)).toBe('Nhiệt độ');
    expect(timelineTitle(item({ title: '85354-9' }), t)).toBe('Huyết áp');
    expect(timelineTitle(item({ type: 'document' }), t)).toBe('Tài liệu');

    expect(timelineSummary(item({ summary: '36.8 Cel' }), t)).toBe('36.8 °C');
    expect(timelineSummary(item({ summary: '152 mm[Hg]' }), t)).toBe('152 mmHg');
    expect(timelineSummary(item({ type: 'encounter', summary: 'in-progress' }), t)).toBe('Đang khám');
    expect(timelineSummary(item({ type: 'condition', summary: 'resolved' }), t)).toBe('Đã khỏi');
    expect(timelineSummary(item({ type: 'allergy', summary: 'unable-to-assess' }), t)).toBe('Chưa đánh giá được');
  });

  it('leaves free text and unknown codes as the server sent them', () => {
    expect(timelineTitle(item({ title: 'Glucose' }), t)).toBe('Glucose');
    expect(timelineSummary(item({ summary: '7.8 mmol/L' }), t)).toBe('7.8 mmol/L');
    expect(timelineSummary(item({ type: 'encounter', summary: 'Đau ngực khi gắng sức' }), t)).toBe(
      'Đau ngực khi gắng sức',
    );
    expect(timelineSummary(item({}), t)).toBeUndefined();
  });
});

describe('Vietnam day bounds', () => {
  it('covers the whole day in UTC+7', () => {
    expect(vnDayStart('2026-11-20')).toBe('2026-11-19T17:00:00.000Z');
    expect(vnDayEnd('2026-11-20')).toBe('2026-11-20T16:59:59.999Z');
  });
});
