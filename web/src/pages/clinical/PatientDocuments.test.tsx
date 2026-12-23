import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { fetchDocumentBlob, isSameOriginPath, putFile, StorageError } from '@/api/documents';
import { resetMockDb } from '@/mocks/handlers';
import { server } from '@/mocks/server';
import { renderApp } from '@/test/render';

// jsdom has no Blob.arrayBuffer, which every browser has
Blob.prototype.arrayBuffer ??= function (this: Blob) {
  return new Promise<ArrayBuffer>((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(new Uint8Array(reader.result as ArrayBuffer).slice().buffer);
    reader.onerror = () => reject(reader.error ?? new Error('read failed'));
    reader.readAsArrayBuffer(this);
  });
};

const UPLOADS = '/api/v1/documents/uploads';
const STORAGE = '/mock-storage/:id';

let opened: string[] = [];

beforeEach(() => {
  resetMockDb();
  opened = [];
  // jsdom cannot navigate: keep what the browser would open
  vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
    opened.push(this.href);
  });
});

afterEach(() => {
  vi.restoreAllMocks();
  vi.useRealTimers();
});

const pdf = (name = 'ket-qua-mau.pdf', content = '%PDF-1.4 mau') =>
  new File([content], name, { type: 'application/pdf' });

const documentsCard = async () =>
  (await screen.findByRole('heading', { name: 'Tài liệu' })).closest('section') as HTMLElement;

const rowOf = (name: string) => screen.getAllByText(name).at(-1)!.closest('li') as HTMLElement;

async function fillUpload(user: ReturnType<typeof userEvent.setup>, file = pdf()) {
  await user.click(within(await documentsCard()).getByRole('button', { name: 'Tải lên' }));
  const dialog = await screen.findByRole('dialog');
  await user.click(within(dialog).getByRole('textbox', { name: /Loại tài liệu/ }));
  await user.click(await screen.findByRole('option', { name: 'Kết quả xét nghiệm' }));
  await user.type(within(dialog).getByRole('textbox', { name: /Tên tài liệu/ }), 'Sinh hóa máu (mẫu)');
  const input = document.querySelector<HTMLInputElement>('input[type="file"]')!;
  fireEvent.change(input, { target: { files: [file] } });
  return { dialog, submit: () => within(dialog).getByRole('button', { name: /^(Tải lên|Thử lại)$/ }) };
}

describe('documents of a patient (WEB-25; D1, D2, D4, D5, D6)', () => {
  it('uploads straight to storage, shows the scan, and then lets the document be opened', async () => {
    const user = userEvent.setup();
    const puts: { auth: string | null; type: string | null }[] = [];
    server.events.on('request:start', ({ request }) => {
      if (request.method === 'PUT') {
        puts.push({ auth: request.headers.get('Authorization'), type: request.headers.get('Content-Type') });
      }
    });
    renderApp('/patients/p-002', 'nurse');
    const { submit } = await fillUpload(user);
    await user.click(submit());

    // scanning: named as such and not openable
    expect(await screen.findByText('Đang quét mã độc')).toBeInTheDocument();
    expect(within(rowOf('Sinh hóa máu (mẫu)')).queryByRole('button', { name: /Xem tài liệu/ })).not.toBeInTheDocument();
    // the signed link is the only credential: the access token never goes to the storage
    expect(puts).toEqual([{ auth: null, type: 'application/pdf' }]);

    await user.click(screen.getByRole('button', { name: 'Kiểm tra lại' }));
    expect(await screen.findByRole('button', { name: 'Xem tài liệu Sinh hóa máu (mẫu)' })).toBeInTheDocument();
    expect(screen.queryByText('Đang quét mã độc')).not.toBeInTheDocument();
    server.events.removeAllListeners();
  });

  it('follows the scan by itself while a document is being scanned', async () => {
    let lists = 0;
    server.use(
      http.get('/fhir/DocumentReference', () => {
        lists += 1;
        return HttpResponse.json({
          resourceType: 'Bundle',
          type: 'searchset',
          entry: [
            {
              resource: {
                resourceType: 'DocumentReference',
                id: 'd-x',
                status: 'current',
                description: 'Phiếu mẫu',
                content: lists > 1 ? [{ attachment: { contentType: 'application/pdf' } }] : undefined,
              },
            },
          ],
        });
      }),
    );
    renderApp('/patients/p-002', 'nurse');
    expect(await screen.findByText('Đang quét mã độc')).toBeInTheDocument();
    expect(
      await screen.findByRole('button', { name: 'Xem tài liệu Phiếu mẫu' }, { timeout: 8_000 }),
    ).toBeInTheDocument();
    expect(lists).toBe(2);
  });

  it('asks for a new upload link once when the first has expired, for the same document', async () => {
    const user = userEvent.setup();
    const keys: (string | null)[] = [];
    let refused = false;
    server.events.on('request:start', ({ request }) => {
      if (new URL(request.url).pathname === UPLOADS) keys.push(request.headers.get('Idempotency-Key'));
    });
    server.use(
      http.put(STORAGE, () => {
        if (refused) return undefined; // the normal storage
        refused = true;
        return new HttpResponse('<Error><Code>AccessDenied</Code></Error>', { status: 403 });
      }),
    );
    renderApp('/patients/p-002', 'nurse');
    const { submit } = await fillUpload(user);
    await user.click(submit());

    expect(await screen.findByText('Đang quét mã độc')).toBeInTheDocument();
    expect(keys).toHaveLength(2);
    expect(keys[0]).toBe(keys[1]);
    expect(screen.getAllByText('Sinh hóa máu (mẫu)')).toHaveLength(1);
    server.events.removeAllListeners();
  });

  it('says so when the storage keeps refusing, and trying again works', async () => {
    const user = userEvent.setup();
    let down = true;
    server.use(http.put(STORAGE, () => (down ? new HttpResponse(null, { status: 403 }) : undefined)));
    renderApp('/patients/p-002', 'nurse');
    const { submit } = await fillUpload(user);
    await user.click(submit());
    expect(await screen.findByText(/Kho lưu trữ không nhận tệp/)).toBeInTheDocument();

    down = false;
    await user.click(submit());
    expect(await screen.findByText('Đang quét mã độc')).toBeInTheDocument();
  });

  it('does not create a second document when the answer of the confirmation was lost', async () => {
    const user = userEvent.setup();
    let lost = true;
    server.use(
      http.post(`${UPLOADS}/:id/complete`, async ({ request }) => {
        if (!lost) return undefined;
        lost = false;
        // the server did complete it; only the answer is lost
        await fetch(request.url, { method: 'POST', headers: request.headers });
        return HttpResponse.error();
      }),
    );
    renderApp('/patients/p-002', 'nurse');
    const { submit } = await fillUpload(user);
    await user.click(submit());
    expect(await screen.findByText(/Không kết nối được máy chủ/)).toBeInTheDocument();

    await user.click(submit());
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
    expect(await screen.findAllByText('Sinh hóa máu (mẫu)')).toHaveLength(1);
  });

  it.each([
    [new File(['x'], 'ghi-chu.txt', { type: 'text/plain' }), 'Chỉ nhận tệp PDF, JPEG hoặc PNG.'],
    [new File([], 'rong.pdf', { type: 'application/pdf' }), 'Tệp rỗng.'],
    [Object.defineProperty(pdf('lon.pdf'), 'size', { value: 20 * 1024 * 1024 + 1 }) as File, 'Tệp lớn hơn 20 MB.'],
  ])('refuses the file %#: nothing is sent (AC-05.1)', async (file, message) => {
    const user = userEvent.setup();
    renderApp('/patients/p-002', 'nurse');
    const { dialog, submit } = await fillUpload(user, file);
    expect(within(dialog).getByText(message)).toBeInTheDocument();
    expect(submit()).toBeDisabled();
  });

  it('opens a document inline and transparently refreshes the link after expiry without row clutter (AC-05.2)', async () => {
    const user = userEvent.setup();
    let links = 0;
    server.use(
      http.post('/api/v1/documents/:id/download-url', () => {
        links += 1;
        return HttpResponse.json({
          url: `https://storage.test/file-${links}`,
          expiresAt: new Date(Date.now() + (links === 1 ? 300 : 300_000)).toISOString(),
          fileName: 'original.pdf',
          contentType: 'application/pdf',
        });
      }),
    );
    renderApp('/patients/p-002', 'doctor');
    const name = 'Kết quả xét nghiệm máu (mẫu)';
    // nothing is asked for (and audited) before the user wants the file
    const open = await screen.findByRole('button', { name: `Xem tài liệu ${name}` });
    expect(links).toBe(0);
    await user.click(open);

    const dialog = await screen.findByRole('dialog');
    expect(within(dialog).getByTitle(name)).toHaveAttribute('src', 'https://storage.test/file-1');
    expect(screen.queryByText(/Liên kết dùng được đến/)).not.toBeInTheDocument();
    expect(screen.queryByText('Mở lại')).not.toBeInTheDocument();

    // Wait past the 300ms TTL of link 1 -> preview closes cleanly; clicking Xem tài liệu again transparently fetches link 2
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
    await user.click(screen.getByRole('button', { name: `Xem tài liệu ${name}` }));
    const dialog2 = await screen.findByRole('dialog');
    expect(within(dialog2).getByTitle(name)).toHaveAttribute('src', 'https://storage.test/file-2');
    expect(links).toBe(2);

    // Clicking "Mở trong tab mới" after the tab slept past expiry does not follow a dead link; it refreshes cleanly
    const now = Date.now();
    vi.spyOn(Date, 'now').mockReturnValue(now + 600_000);
    const openTab = within(dialog2).getByRole('link', { name: 'Mở trong tab mới' });
    act(() => {
      fireEvent.click(openTab);
    });
    await waitFor(() => expect(opened).toEqual(['https://storage.test/file-3']));
  });

  it('opens a same-origin /api/v1/documents/:id/content link with Bearer auth and creates a blob: URL', async () => {
    const user = userEvent.setup();
    let seenAuth: string | null = null;
    Object.defineProperty(URL, 'createObjectURL', {
      configurable: true,
      writable: true,
      value: vi.fn(() => 'blob:http://localhost/doc-blob-1'),
    });
    Object.defineProperty(URL, 'revokeObjectURL', {
      configurable: true,
      writable: true,
      value: vi.fn(),
    });
    server.use(
      http.post('/api/v1/documents/:id/download-url', ({ params }) =>
        HttpResponse.json({
          url: `/api/v1/documents/${String(params['id'])}/content`,
          expiresAt: new Date(Date.now() + 300_000).toISOString(),
          fileName: 'original.pdf',
          contentType: 'application/pdf',
        }),
      ),
      http.get('/api/v1/documents/:id/content', ({ request }) => {
        seenAuth = request.headers.get('Authorization');
        return new HttpResponse('%PDF-1.4\n%%EOF', {
          status: 200,
          headers: { 'Content-Type': 'application/pdf' },
        });
      }),
    );
    const { unmount } = renderApp('/patients/p-002', 'doctor');
    const name = 'Kết quả xét nghiệm máu (mẫu)';
    await user.click(await screen.findByRole('button', { name: `Xem tài liệu ${name}` }));
    const dialog = await screen.findByRole('dialog');
    expect(seenAuth).toMatch(/^Bearer /);
    expect(within(dialog).getByTitle(name)).toHaveAttribute('src', 'blob:http://localhost/doc-blob-1');
    unmount();
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:http://localhost/doc-blob-1');
  });

  it.each([
    { refusals: 1, status: 403, links: 2, opens: true },
    { refusals: 2, status: 403, links: 2, opens: false },
    { refusals: 1, status: 404, links: 1, opens: false },
  ])(
    'asks for a new same-origin link once, and only on 403 ($refusals x $status)',
    async ({ refusals, status, links, opens }) => {
      const user = userEvent.setup();
      Object.defineProperty(URL, 'createObjectURL', {
        configurable: true,
        writable: true,
        value: vi.fn(() => 'blob:http://localhost/doc-blob-retry'),
      });
      Object.defineProperty(URL, 'revokeObjectURL', { configurable: true, writable: true, value: vi.fn() });
      let issued = 0;
      const fetched: (string | null)[] = [];
      server.use(
        http.post('/api/v1/documents/:id/download-url', ({ params }) => {
          issued += 1;
          return HttpResponse.json({
            url: `/api/v1/documents/${String(params['id'])}/content?exp=1&sig=link-${issued}`,
            expiresAt: new Date(Date.now() + 300_000).toISOString(),
            fileName: 'original.pdf',
            contentType: 'application/pdf',
          });
        }),
        http.get('/api/v1/documents/:id/content', ({ request }) => {
          fetched.push(new URL(request.url).searchParams.get('sig'));
          if (fetched.length <= refusals) return HttpResponse.json({ code: 'forbidden' }, { status });
          return new HttpResponse('%PDF-1.4\n%%EOF', { headers: { 'Content-Type': 'application/pdf' } });
        }),
      );
      renderApp('/patients/p-002', 'doctor');
      const name = 'Kết quả xét nghiệm máu (mẫu)';
      await user.click(await screen.findByRole('button', { name: `Xem tài liệu ${name}` }));
      if (opens) {
        const dialog = await screen.findByRole('dialog');
        expect(within(dialog).getByTitle(name)).toHaveAttribute('src', 'blob:http://localhost/doc-blob-retry');
      } else {
        expect(await screen.findByRole('alert')).toBeInTheDocument();
        expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
      }
      expect(issued).toBe(links);
      expect(fetched).toEqual(['link-1', 'link-2'].slice(0, links));
    },
  );

  it('does not call URL.createObjectURL or leak a PHI blob when unmounted while fetchDocumentBlob is pending', async () => {
    const user = userEvent.setup();
    const createSpy = vi.fn(() => 'blob:http://localhost/doc-blob-leaked');
    const revokeSpy = vi.fn();
    Object.defineProperty(URL, 'createObjectURL', {
      configurable: true,
      writable: true,
      value: createSpy,
    });
    Object.defineProperty(URL, 'revokeObjectURL', {
      configurable: true,
      writable: true,
      value: revokeSpy,
    });

    let contentRequested = false;
    let resolveContent!: (res: Response) => void;
    server.use(
      http.post('/api/v1/documents/:id/download-url', ({ params }) =>
        HttpResponse.json({
          url: `/api/v1/documents/${String(params['id'])}/content`,
          expiresAt: new Date(Date.now() + 300_000).toISOString(),
          fileName: 'original.pdf',
          contentType: 'application/pdf',
        }),
      ),
      http.get('/api/v1/documents/:id/content', () => {
        contentRequested = true;
        return new Promise<Response>((resolve) => {
          resolveContent = resolve;
        });
      }),
    );

    const { unmount } = renderApp('/patients/p-002', 'doctor');
    const name = 'Kết quả xét nghiệm máu (mẫu)';
    await user.click(await screen.findByRole('button', { name: `Xem tài liệu ${name}` }));
    await waitFor(() => expect(contentRequested).toBe(true));

    unmount();
    resolveContent(
      new HttpResponse('%PDF-1.4\n%%EOF', {
        status: 200,
        headers: { 'Content-Type': 'application/pdf' },
      }),
    );
    await new Promise((r) => setTimeout(r, 30));

    expect(createSpy).not.toHaveBeenCalled();
    expect(opened).toEqual([]);
  });

  it('refuses a protocol-relative // download-url without leaking Authorization or opening the link', async () => {
    const user = userEvent.setup();
    const fetchSpy = vi.spyOn(globalThis, 'fetch');
    server.use(
      http.post('/api/v1/documents/:id/download-url', () =>
        HttpResponse.json({
          url: '//evil.example.com/content',
          expiresAt: new Date(Date.now() + 300_000).toISOString(),
          fileName: 'original.pdf',
          contentType: 'application/pdf',
        }),
      ),
    );
    renderApp('/patients/p-002', 'doctor');
    const name = 'Kết quả xét nghiệm máu (mẫu)';
    await user.click(await screen.findByRole('button', { name: `Xem tài liệu ${name}` }));
    expect(await screen.findByRole('alert')).toBeInTheDocument();
    expect(opened).toEqual([]);
    expect(
      fetchSpy.mock.calls.some(([input]) => {
        const raw = typeof input === 'string' ? input : input instanceof URL ? input.href : input.url;
        return new URL(raw, 'https://shp.local').hostname === 'evil.example.com';
      }),
    ).toBe(false);
  });

  it('explains a document that cannot be opened', async () => {
    const user = userEvent.setup();
    server.use(
      http.post('/api/v1/documents/:id/download-url', () =>
        HttpResponse.json({ code: 'invalid-state-transition', detail: 'x' }, { status: 409 }),
      ),
    );
    renderApp('/patients/p-002', 'doctor');
    await user.click(await screen.findByRole('button', { name: 'Xem tài liệu Kết quả xét nghiệm máu (mẫu)' }));
    expect(await screen.findByText(/Tài liệu chưa sẵn sàng/)).toBeInTheDocument();
    expect(opened).toEqual([]);
  });

  it('a doctor releases a document after a warning; it can be released only once', async () => {
    const user = userEvent.setup();
    const notes: unknown[] = [];
    server.events.on('request:start', ({ request }) => {
      if (request.url.endsWith('/release'))
        void request
          .clone()
          .json()
          .then((b) => notes.push(b));
    });
    renderApp('/patients/p-002', 'doctor');
    const name = 'Kết quả xét nghiệm máu (mẫu)';
    await user.click(await screen.findByRole('button', { name: `Phát hành ${name} cho bệnh nhân` }));
    const dialog = await screen.findByRole('dialog');
    expect(within(dialog).getByText(/Không thể thu hồi/)).toBeInTheDocument();
    await user.type(within(dialog).getByLabelText(/Ghi chú/), 'Bình thường');
    await user.click(within(dialog).getByRole('button', { name: 'Phát hành' }));

    await waitFor(() => expect(within(rowOf(name)).getByText('Đã phát hành')).toBeInTheDocument());
    expect(screen.queryByRole('button', { name: `Phát hành ${name} cho bệnh nhân` })).not.toBeInTheDocument();
    expect(notes).toEqual([{ note: 'Bình thường' }]);
    server.events.removeAllListeners();
  });

  it('explains a release that the server refuses', async () => {
    const user = userEvent.setup();
    server.use(
      http.post('/api/v1/documents/:id/release', () =>
        HttpResponse.json({ code: 'invalid-state-transition', detail: 'x' }, { status: 409 }),
      ),
    );
    renderApp('/patients/p-002', 'doctor');
    await user.click(await screen.findByRole('button', { name: /Phát hành Kết quả/ }));
    await user.click(within(await screen.findByRole('dialog')).getByRole('button', { name: 'Phát hành' }));
    expect(await screen.findByText(/đã được phát hành trước đó/)).toBeInTheDocument();
  });

  it('a nurse may open but not release', async () => {
    renderApp('/patients/p-002', 'nurse');
    expect(
      await screen.findByRole('button', { name: 'Xem tài liệu Kết quả xét nghiệm máu (mẫu)' }),
    ).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /Phát hành/ })).not.toBeInTheDocument();
  });

  it('reads every page and lists the newest first', async () => {
    const tokens: (string | null)[] = [];
    server.use(
      http.get('/fhir/DocumentReference', ({ request }) => {
        const token = new URL(request.url).searchParams.get('_page_token');
        tokens.push(token);
        const n = token ? 2 : 1;
        return HttpResponse.json({
          resourceType: 'Bundle',
          type: 'searchset',
          link: token ? [] : [{ relation: 'next', url: '/fhir/DocumentReference?_page_token=t%2B2' }],
          entry: [
            {
              resource: {
                resourceType: 'DocumentReference',
                id: `d-${n}`,
                status: n === 1 ? 'entered-in-error' : 'current',
                date: `2026-0${n}-01T00:00:00Z`,
                description: `Tài liệu số ${n}`,
                content: [{ attachment: { contentType: 'application/pdf' } }],
              },
            },
          ],
        });
      }),
    );
    renderApp('/patients/p-002', 'nurse');
    await screen.findByText('Tài liệu số 2');
    expect(tokens).toEqual([null, 't+2']);
    const card = within(await documentsCard());
    expect(card.getAllByText(/Tài liệu số/).map((e) => e.textContent)).toEqual(['Tài liệu số 2', 'Tài liệu số 1']);
    // entered in error: shown as such, never openable
    expect(card.getByText('Ghi nhầm')).toBeInTheDocument();
    expect(card.queryByRole('button', { name: 'Xem tài liệu Tài liệu số 1' })).not.toBeInTheDocument();
  });
});

describe('my documents (US-039, AC-05.3)', () => {
  it('a patient sees and opens only the released documents', async () => {
    const user = userEvent.setup();
    renderApp('/documents', 'patient');
    await user.click(await screen.findByRole('button', { name: 'Xem tài liệu Công thức máu (mẫu)' }));
    expect(await screen.findByRole('dialog')).toBeInTheDocument();
    expect(screen.queryByText(/Liên kết dùng được đến/)).not.toBeInTheDocument();
    expect(screen.queryByText('Mở lại')).not.toBeInTheDocument();
    expect(screen.queryByText('Giấy chuyển tuyến (mẫu)')).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /Phát hành|Tải lên/ })).not.toBeInTheDocument();
  });

  it('says when nothing has been released yet', async () => {
    server.use(
      http.get('/fhir/DocumentReference', () => HttpResponse.json({ resourceType: 'Bundle', type: 'searchset' })),
    );
    renderApp('/documents', 'patient');
    expect(await screen.findByText('Chưa có tài liệu nào được phát hành cho bạn.')).toBeInTheDocument();
  });
});

describe('putFile', () => {
  class FakeXhr {
    static last: FakeXhr;
    status = 200;
    openedUrl = '';
    headers: Record<string, string> = {};
    upload: { onprogress?: (e: Partial<ProgressEvent>) => void } = {};
    onload?: () => void;
    onerror?: () => void;
    onabort?: () => void;
    constructor() {
      FakeXhr.last = this;
    }
    open(_method: string, url: string) {
      this.openedUrl = url;
    }
    setRequestHeader(name: string, value: string) {
      this.headers[name] = value;
    }
    send() {}
    abort() {
      this.onabort?.();
    }
  }
  const upload = { method: 'PUT' as const, url: 'https://storage.test/x', headers: {}, expiresAt: '' };

  beforeEach(() => vi.stubGlobal('XMLHttpRequest', FakeXhr));
  afterEach(() => vi.unstubAllGlobals());

  it('reports the progress in percent without sending Authorization to external storage', async () => {
    const seen: number[] = [];
    const done = putFile(upload, pdf(), (p) => seen.push(p));
    expect(FakeXhr.last.headers['Authorization']).toBeUndefined();
    FakeXhr.last.upload.onprogress?.({ lengthComputable: true, loaded: 25, total: 100 });
    FakeXhr.last.upload.onprogress?.({ lengthComputable: false, loaded: 30, total: 0 });
    FakeXhr.last.upload.onprogress?.({ lengthComputable: true, loaded: 100, total: 100 });
    FakeXhr.last.onload?.();
    await done;
    expect(seen).toEqual([25, 100]);
  });

  it('attaches Authorization Bearer header for same-origin /api/... upload-content proxy URLs', async () => {
    renderApp('/patients/p-002', 'nurse');
    await screen.findByRole('heading', { name: 'Tài liệu' });
    const sameOriginUpload = {
      method: 'PUT' as const,
      url: '/api/v1/documents/doc-1/upload-content',
      headers: { 'Content-Type': 'application/pdf' },
      expiresAt: '',
    };
    const done = putFile(sameOriginUpload, pdf(), () => {});
    await waitFor(() => expect(FakeXhr.last?.openedUrl).toContain('/api/v1/documents/doc-1/upload-content'));
    expect(FakeXhr.last.headers['Content-Type']).toBe('application/pdf');
    expect(FakeXhr.last.headers['Authorization']).toMatch(/^Bearer /);
    FakeXhr.last.onload?.();
    await done;
  });

  it('rejects protocol-relative // URLs without opening an XHR or attaching Authorization', async () => {
    renderApp('/patients/p-002', 'nurse');
    await screen.findByRole('heading', { name: 'Tài liệu' });
    FakeXhr.last = undefined as unknown as FakeXhr;
    const origSend = FakeXhr.prototype.send;
    FakeXhr.prototype.send = function (this: FakeXhr) {
      this.onload?.();
    };
    try {
      for (const unsafeUrl of ['//evil.example.com/upload', '/\\evil.example.com/upload']) {
        await expect(
          putFile(
            {
              method: 'PUT',
              url: unsafeUrl,
              headers: { 'Content-Type': 'application/pdf' },
              expiresAt: '',
            },
            pdf(),
            () => {},
          ),
        ).rejects.toBeInstanceOf(StorageError);
        expect(FakeXhr.last).toBeUndefined();
      }
    } finally {
      FakeXhr.prototype.send = origSend;
    }
  });

  it('rejects protocol-relative // URLs in fetchDocumentBlob and isSameOriginPath without attaching Authorization', async () => {
    renderApp('/patients/p-002', 'doctor');
    await screen.findByRole('heading', { name: 'Tài liệu' });
    const fetchSpy = vi.spyOn(globalThis, 'fetch');

    expect(isSameOriginPath('/api/v1/documents/d-1/content')).toBe(true);
    expect(isSameOriginPath('//evil.example.com/content')).toBe(false);
    expect(isSameOriginPath('/\\evil.example.com/content')).toBe(false);
    expect(isSameOriginPath('https://storage.test/file')).toBe(false);

    for (const unsafeUrl of ['//evil.example.com/content', '/\\evil.example.com/content']) {
      await expect(fetchDocumentBlob(unsafeUrl, 'application/pdf')).rejects.toBeInstanceOf(StorageError);
    }
    expect(
      fetchSpy.mock.calls.some(([input]) => {
        const raw = typeof input === 'string' ? input : input instanceof URL ? input.href : input.url;
        return new URL(raw, 'https://shp.local').hostname === 'evil.example.com';
      }),
    ).toBe(false);
  });

  it('stops when the user cancels', async () => {
    const controller = new AbortController();
    const done = putFile(upload, pdf(), () => {}, controller.signal);
    controller.abort();
    await expect(done).rejects.toMatchObject({ name: 'AbortError' });
    await expect(putFile(upload, pdf(), () => {}, controller.signal)).rejects.toMatchObject({ name: 'AbortError' });
  });
});
