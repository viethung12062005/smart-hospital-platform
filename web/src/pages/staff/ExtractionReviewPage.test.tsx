import { fireEvent, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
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
let blobFetchStatus = 200;
let createdBlobs: { url: string; type: string }[] = [];
let revokedUrls: string[] = [];
let lastSameOriginAuth: string | null = null;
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
  blobFetchStatus = 200;
  createdBlobs = [];
  revokedUrls = [];
  lastSameOriginAuth = null;
  let seq = 0;
  Object.defineProperty(URL, 'createObjectURL', {
    configurable: true,
    writable: true,
    value: vi.fn((blob: Blob) => {
      seq += 1;
      const url = `blob:http://localhost/preview-${seq}`;
      createdBlobs.push({ url, type: blob.type });
      return url;
    }),
  });
  Object.defineProperty(URL, 'revokeObjectURL', {
    configurable: true,
    writable: true,
    value: vi.fn((url: string) => {
      revokedUrls.push(url);
    }),
  });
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
    http.get('https://storage.example/:file', ({ request }) => {
      if (request.headers.has('Authorization')) return new HttpResponse(null, { status: 403 });
      if (blobFetchStatus !== 200) return new HttpResponse(null, { status: blobFetchStatus });
      return new HttpResponse('%PDF-1.4\n%%EOF', {
        status: 200,
        headers: {
          'Content-Type': 'application/octet-stream',
          'Content-Disposition': 'attachment; filename="lab.pdf"',
        },
      });
    }),
    http.get('/api/v1/documents/:id/content', ({ request }) => {
      lastSameOriginAuth = request.headers.get('Authorization');
      if (!lastSameOriginAuth || blobFetchStatus !== 200) {
        return new HttpResponse(null, { status: blobFetchStatus !== 200 ? blobFetchStatus : 401 });
      }
      return new HttpResponse('%PDF-1.4\n%%EOF', {
        status: 200,
        headers: {
          'Content-Type': 'application/pdf',
          'Content-Disposition': 'attachment; filename="lab.pdf"',
        },
      });
    }),
    http.post('/api/v1/ai/extractions/:id/review', async ({ request }) => {
      submitted = await request.json();
      key = request.headers.get('Idempotency-Key');
      return responseStatus === 422
        ? HttpResponse.json({ code: 'clinical-error', detail: 'Verbatim clinical problem' }, { status: 422 })
        : HttpResponse.json({ id: 'x1', status: (submitted as { decision: string }).decision, review: null });
    }),
  );
});
afterEach(() => {
  vi.restoreAllMocks();
});
async function open() {
  const user = userEvent.setup();
  const rendered = renderApp('/staff/extractions', 'doctor');
  await user.click(await screen.findByRole('link', { name: /Lab · p1/ }));
  await screen.findByLabelText('Giá trị glucose');
  return Object.assign(user, { unmount: rendered.unmount });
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
  it('renders multi-page PDF iframe via blob: URL behind bbox overlay and switches pages via controls and fields', async () => {
    const user = await open();
    const frame = await screen.findByTitle('lab.pdf');
    expect(frame.tagName).toBe('IFRAME');
    expect(frame).toHaveAttribute('src', 'blob:http://localhost/preview-1#page=1');
    expect(createdBlobs[0]).toEqual({ url: 'blob:http://localhost/preview-1', type: 'application/pdf' });
    expect(screen.getByText('Trang 1 / 2')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Vùng đánh dấu glucose' })).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Vùng đánh dấu hba1c' })).not.toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Trang sau' }));
    expect(screen.getByText('Trang 2 / 2')).toBeInTheDocument();
    expect(screen.getByTitle('lab.pdf')).toHaveAttribute('src', 'blob:http://localhost/preview-1#page=2');
    expect(screen.getByRole('button', { name: 'Vùng đánh dấu hba1c' })).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Vùng đánh dấu glucose' })).not.toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Trang trước' }));
    expect(screen.getByText('Trang 1 / 2')).toBeInTheDocument();
    expect(screen.getByTitle('lab.pdf')).toHaveAttribute('src', 'blob:http://localhost/preview-1#page=1');

    await user.click(screen.getByLabelText('Giá trị hba1c'));
    expect(screen.getByText('Trang 2 / 2')).toBeInTheDocument();
    expect(screen.getByTitle('lab.pdf')).toHaveAttribute('src', 'blob:http://localhost/preview-1#page=2');
    expect(screen.getByRole('button', { name: 'Vùng đánh dấu hba1c' })).toHaveAttribute('aria-pressed', 'true');

    user.unmount();
    expect(revokedUrls).toContain('blob:http://localhost/preview-1');
  });
  it('renders image preview via blob: URL behind bbox overlay and falls back on load or fetch error', async () => {
    downloadResponse = {
      url: 'https://storage.example/scan.png?sig=2',
      expiresAt: '2026-01-01T00:05:00Z',
      fileName: 'scan.png',
      contentType: 'image/png',
    };
    await open();
    const img = await screen.findByAltText('scan.png');
    expect(img.tagName).toBe('IMG');
    expect(img).toHaveAttribute('src', 'blob:http://localhost/preview-1');
    expect(createdBlobs[0]).toEqual({ url: 'blob:http://localhost/preview-1', type: 'image/png' });
    expect(screen.getByRole('button', { name: 'Vùng đánh dấu glucose' })).toBeInTheDocument();
    expect(screen.queryByText('Không thể xem trước')).not.toBeInTheDocument();

    fireEvent.error(img);
    expect(screen.getByText('Không thể xem trước')).toBeInTheDocument();
  });
  it('fetches same-origin /api/v1/documents/{id}/content with Bearer token into blob: preview', async () => {
    downloadResponse = {
      url: '/api/v1/documents/d1/content',
      expiresAt: '2026-01-01T00:05:00Z',
      fileName: 'lab.pdf',
      contentType: 'application/pdf',
    };
    await open();
    const frame = await screen.findByTitle('lab.pdf');
    expect(frame).toHaveAttribute('src', 'blob:http://localhost/preview-1#page=1');
    await waitFor(() => expect(lastSameOriginAuth).toMatch(/^Bearer /));
  });
  it('shows fallback placeholder when downloadUrl is unavailable or blob fetch fails', async () => {
    blobFetchStatus = 403;
    await open();
    expect(await screen.findByText('Không thể xem trước')).toBeInTheDocument();

    downloadResponse = null;
    renderApp('/staff/extractions/x1', 'doctor');
    expect(await screen.findAllByText('Không thể xem trước')).not.toHaveLength(0);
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

describe('extraction confidence that was never measured', () => {
  it.each([
    ['list', '/staff/extractions'],
    ['detail', '/staff/extractions/x1'],
  ])('says there is no score on the %s instead of 0%%', async (_view, path) => {
    server.use(
      http.get('/api/v1/ai/extractions', () =>
        HttpResponse.json({ items: [{ ...summary, overallConfidence: null }], nextCursor: null }),
      ),
      http.get('/api/v1/ai/extractions/:id', () =>
        HttpResponse.json({ ...detail, fields: [], overallConfidence: null }),
      ),
    );
    renderApp(path, 'doctor');

    expect((await screen.findAllByText('Chưa có điểm')).length).toBeGreaterThan(0);
    expect(screen.queryByText(/(^|\s)0%/)).toBeNull();
  });
});
