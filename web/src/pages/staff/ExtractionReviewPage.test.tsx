import { fireEvent, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { beforeEach, describe, expect, it } from 'vitest';
import { server } from '@/mocks/server';
import { renderApp } from '@/test/render';

const summary = {
  id: 'x1',
  documentId: 'd1',
  patientId: 'p1',
  status: 'needs-review',
  docType: 'Lab',
  overallConfidence: 0.7,
  suggestedAccept: false,
  createdAt: '2026-01-01',
};
const detail = {
  ...summary,
  fields: [
    { name: 'glucose', value: '5', unit: 'mmol', confidence: 0.8, page: 1, bbox: [0.1, 0.1, 0.2, 0.1] },
    { name: 'hba1c', value: '6.2', unit: '%', confidence: 0.92, page: 2, bbox: [0.3, 0.4, 0.2, 0.1] },
  ],
  ocr: { engine: 'test', pages: 2 },
  review: null,
};
let submitted: unknown;
let key: string | null;
let responseStatus = 200;
let downloadResponse: { url: string; expiresAt: string; fileName: string; contentType: string } | null = {
  url: 'https://storage.example/lab.pdf?sig=1',
  expiresAt: '2026-01-01T00:05:00Z',
  fileName: 'lab.pdf',
  contentType: 'application/pdf',
};
beforeEach(() => {
  submitted = undefined;
  key = null;
  responseStatus = 200;
  downloadResponse = {
    url: 'https://storage.example/lab.pdf?sig=1',
    expiresAt: '2026-01-01T00:05:00Z',
    fileName: 'lab.pdf',
    contentType: 'application/pdf',
  };
  server.use(
    http.get('/api/v1/ai/extractions', ({ request }) => {
      const url = new URL(request.url);
      return HttpResponse.json({
        items: url.searchParams.get('patient') && url.searchParams.get('patient') !== 'p1' ? [] : [summary],
        nextCursor: null,
      });
    }),
    http.get('/api/v1/ai/extractions/:id', () => HttpResponse.json(detail)),
    http.post('/api/v1/documents/:id/download-url', () =>
      downloadResponse ? HttpResponse.json(downloadResponse) : new HttpResponse(null, { status: 404 }),
    ),
    http.post('/api/v1/ai/extractions/:id/review', async ({ request }) => {
      submitted = await request.json();
      key = request.headers.get('Idempotency-Key');
      return responseStatus === 422
        ? HttpResponse.json({ code: 'clinical-error', detail: 'Verbatim clinical problem' }, { status: 422 })
        : HttpResponse.json({ id: 'x1', status: (submitted as { decision: string }).decision, review: null });
    }),
  );
});
async function open() {
  const user = userEvent.setup();
  renderApp('/staff/extractions', 'doctor');
  await user.click(await screen.findByRole('link', { name: /Lab · p1/ }));
  await screen.findByLabelText('Giá trị glucose');
  return user;
}
describe('extraction review', () => {
  it('filters the queue by patient', async () => {
    const user = userEvent.setup();
    renderApp('/staff/extractions', 'nurse');
    await screen.findByRole('link', { name: /Lab · p1/ });
    await user.type(screen.getByLabelText('ID bệnh nhân'), 'other');
    expect(await screen.findByLabelText('ID bệnh nhân')).toHaveValue('other');
    expect(await screen.findByRole('heading', { name: 'Đánh giá trích xuất' })).toBeInTheDocument();
  });
  it('renders multi-page PDF iframe behind bbox overlay and switches pages via controls and fields', async () => {
    const user = await open();
    const frame = await screen.findByTitle('lab.pdf');
    expect(frame.tagName).toBe('IFRAME');
    expect(frame).toHaveAttribute('src', 'https://storage.example/lab.pdf?sig=1#page=1');
    expect(screen.getByText('Trang 1 / 2')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Vùng đánh dấu glucose' })).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Vùng đánh dấu hba1c' })).not.toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Trang sau' }));
    expect(screen.getByText('Trang 2 / 2')).toBeInTheDocument();
    expect(screen.getByTitle('lab.pdf')).toHaveAttribute('src', 'https://storage.example/lab.pdf?sig=1#page=2');
    expect(screen.getByRole('button', { name: 'Vùng đánh dấu hba1c' })).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Vùng đánh dấu glucose' })).not.toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Trang trước' }));
    expect(screen.getByText('Trang 1 / 2')).toBeInTheDocument();
    expect(screen.getByTitle('lab.pdf')).toHaveAttribute('src', 'https://storage.example/lab.pdf?sig=1#page=1');

    await user.click(screen.getByLabelText('Giá trị hba1c'));
    expect(screen.getByText('Trang 2 / 2')).toBeInTheDocument();
    expect(screen.getByTitle('lab.pdf')).toHaveAttribute('src', 'https://storage.example/lab.pdf?sig=1#page=2');
    expect(screen.getByRole('button', { name: 'Vùng đánh dấu hba1c' })).toHaveAttribute('aria-pressed', 'true');
  });
  it('renders image preview behind bbox overlay and falls back on load error', async () => {
    downloadResponse = {
      url: 'https://storage.example/scan.png?sig=2',
      expiresAt: '2026-01-01T00:05:00Z',
      fileName: 'scan.png',
      contentType: 'image/png',
    };
    await open();
    const img = await screen.findByAltText('scan.png');
    expect(img.tagName).toBe('IMG');
    expect(img).toHaveAttribute('src', 'https://storage.example/scan.png?sig=2');
    expect(screen.getByRole('button', { name: 'Vùng đánh dấu glucose' })).toBeInTheDocument();
    expect(screen.queryByText('Không thể xem trước')).not.toBeInTheDocument();

    fireEvent.error(img);
    expect(screen.getByText('Không thể xem trước')).toBeInTheDocument();
  });
  it('shows fallback placeholder when downloadUrl is unavailable', async () => {
    downloadResponse = null;
    await open();
    expect(await screen.findByText('Không thể xem trước')).toBeInTheDocument();
  });
  it('highlights low confidence and selects a box on field focus, then accepts edits', async () => {
    const user = await open();
    expect(screen.getByText('Độ tin cậy thấp')).toBeInTheDocument();
    const value = screen.getByLabelText('Giá trị glucose');
    await user.click(value);
    expect(screen.getByRole('button', { name: 'Vùng đánh dấu glucose' })).toHaveAttribute('aria-pressed', 'true');
    await user.clear(value);
    await user.type(value, '6');
    await user.click(screen.getByRole('button', { name: 'Chấp nhận và lưu hồ sơ' }));
    expect(await screen.findByText('Đã chấp nhận', { selector: 'p' })).toBeInTheDocument();
    expect(key).toBeTruthy();
    expect(submitted).toEqual({
      decision: 'accepted',
      fields: [
        { name: 'glucose', value: '6', unit: 'mmol' },
        { name: 'hba1c', value: '6.2', unit: '%' },
      ],
    });
  });
  it('rejects', async () => {
    const user = await open();
    await user.click(screen.getByRole('button', { name: 'Từ chối' }));
    expect(await screen.findByText('Đã từ chối', { selector: 'p' })).toBeInTheDocument();
    expect(submitted).toMatchObject({ decision: 'rejected' });
  });
  it('shows clinical validation detail verbatim', async () => {
    responseStatus = 422;
    const user = await open();
    await user.click(screen.getByRole('button', { name: 'Chấp nhận và lưu hồ sơ' }));
    expect(await screen.findByText('clinical-error: Verbatim clinical problem')).toBeInTheDocument();
  });
});
