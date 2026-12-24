import type { Parameters } from '@medplum/fhirtypes';
import { screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { mockDb, resetMockDb } from '@/mocks/handlers';
import { server } from '@/mocks/server';
import { renderApp } from '@/test/render';

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

// Wednesday 04/11/2026 09:00 local system time: matches seed dates in createDb().
beforeEach(() => {
  vi.useFakeTimers({ toFake: ['Date'] });
  vi.setSystemTime(new Date(2026, 10, 4, 9, 0, 0));
  resetMockDb();
});
afterEach(() => {
  vi.useRealTimers();
});

async function goToConfirmStep(user: ReturnType<typeof userEvent.setup>) {
  renderApp('/book?specialty=cardiology&practitioner=pr-001', 'patient');
  const slots = await screen.findAllByRole('option');
  await user.click(slots[0]!);
  await user.click(screen.getByRole('button', { name: 'Tiếp tục' }));
  await screen.findByRole('button', { name: 'Đặt lịch' });
}

describe('BookAppointmentPage (WEB-04)', () => {
  it('submits FHIR Parameters with Idempotency-Key and shows confirmation in Vietnam time', async () => {
    const user = userEvent.setup();
    let seenKey: string | null = null;
    let seenBody: Parameters | undefined;

    server.use(
      http.post('/fhir/Appointment/$book', async ({ request }) => {
        seenKey = request.headers.get('Idempotency-Key');
        seenBody = (await request.json()) as Parameters;
        return HttpResponse.json(
          {
            resourceType: 'Appointment',
            id: 'a-created-1',
            meta: { versionId: '1' },
            status: 'booked',
            start: '2026-11-05T01:00:00Z',
            end: '2026-11-05T01:30:00Z',
          },
          { status: 201, headers: { ETag: 'W/"1"' } },
        );
      }),
    );

    await goToConfirmStep(user);
    await user.type(screen.getByLabelText('Lý do khám (không bắt buộc)'), 'Đau ngực nhẹ');
    await user.click(screen.getByRole('button', { name: 'Đặt lịch' }));

    expect(await screen.findByText('Đặt lịch thành công')).toBeInTheDocument();
    expect(screen.getByText(/08:00 · 05\/11\/2026/)).toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'Xem lịch hẹn của tôi' })).toHaveAttribute('href', '/appointments');
    expect(seenKey).toMatch(UUID_RE);
    expect(seenBody?.parameter).toEqual(
      expect.arrayContaining([
        expect.objectContaining({ name: 'patient', valueReference: { reference: 'Patient/p-001' } }),
        expect.objectContaining({ name: 'comment', valueString: 'Đau ngực nhẹ' }),
        expect.objectContaining({ name: 'channel', valueCode: 'web' }),
      ]),
    );
  });

  it('prevents double-click so rapid clicks only send one $book request', async () => {
    const user = userEvent.setup();
    let calls = 0;
    let release!: () => void;
    const gate = new Promise<void>((resolve) => {
      release = resolve;
    });

    server.use(
      http.post('/fhir/Appointment/$book', async () => {
        calls++;
        await gate;
        return HttpResponse.json(
          {
            resourceType: 'Appointment',
            id: 'a-dbl-1',
            meta: { versionId: '1' },
            status: 'booked',
            start: '2026-11-05T01:00:00Z',
            end: '2026-11-05T01:30:00Z',
          },
          { status: 201 },
        );
      }),
    );

    await goToConfirmStep(user);
    const submitBtn = screen.getByRole('button', { name: 'Đặt lịch' });
    await user.dblClick(submitBtn);

    await waitFor(() => expect(calls).toBe(1));
    expect(submitBtn).toBeDisabled();
    const note = screen.getByLabelText('Lý do khám (không bắt buộc)');
    expect(note).toBeDisabled();
    expect(screen.getByRole('button', { name: 'Quay lại' })).toBeDisabled();
    await user.click(screen.getByRole('button', { name: /Bác sĩ và giờ/ }));
    expect(note).toBeInTheDocument();

    release();
    expect(await screen.findByText('Đặt lịch thành công')).toBeInTheDocument();
    expect(calls).toBe(1);
  });

  it('uses a new Idempotency-Key after a 4xx or edit, and reuses the same key across 5xx retries', async () => {
    const user = userEvent.setup();
    const keys: string[] = [];
    let attempt = 0;

    server.use(
      http.post('/fhir/Appointment/$book', ({ request }) => {
        keys.push(request.headers.get('Idempotency-Key') ?? '');
        attempt++;
        if (attempt === 1) {
          return HttpResponse.json({ code: 'internal-error', detail: 'Temporary error' }, { status: 503 });
        }
        if (attempt === 2) {
          return HttpResponse.json(
            {
              resourceType: 'OperationOutcome',
              issue: [
                {
                  severity: 'error',
                  code: 'conflict',
                  diagnostics: 'Giờ khám này không còn trống.',
                  details: { coding: [{ code: 'slot-unavailable' }] },
                },
              ],
            },
            { status: 409 },
          );
        }
        return HttpResponse.json(
          {
            resourceType: 'Appointment',
            id: 'a-retry-1',
            meta: { versionId: '1' },
            status: 'booked',
            start: '2026-11-05T01:00:00Z',
            end: '2026-11-05T01:30:00Z',
          },
          { status: 201 },
        );
      }),
    );

    await goToConfirmStep(user);

    // 1st click -> 503: keep the same key for retry
    await user.click(screen.getByRole('button', { name: 'Đặt lịch' }));
    expect(await screen.findByText('Temporary error')).toBeInTheDocument();

    // 2nd click (same request) -> reuses key[0], returns 409 (4xx resets key)
    await user.click(screen.getByRole('button', { name: 'Đặt lịch' }));
    expect(await screen.findByText('Giờ khám này không còn trống.')).toBeInTheDocument();
    expect(keys[1]).toBe(keys[0]);

    // 3rd click after 4xx -> must generate a new Idempotency-Key
    await user.click(screen.getByRole('button', { name: 'Đặt lịch' }));
    expect(await screen.findByText('Đặt lịch thành công')).toBeInTheDocument();
    expect(keys).toHaveLength(3);
    expect(keys[2]).toMatch(UUID_RE);
    expect(keys[2]).not.toBe(keys[0]);
  });

  it('shows S11 suggested slots on 409 (including another doctor) and books the chosen suggestion with a new key', async () => {
    const user = userEvent.setup();
    const keys: string[] = [];
    const bookedSlots: string[] = [];
    let attempt = 0;

    server.use(
      http.post('/fhir/Appointment/$book', async ({ request }) => {
        keys.push(request.headers.get('Idempotency-Key') ?? '');
        const body = (await request.json()) as Parameters;
        const slotRef = body.parameter?.find((p) => p.name === 'slot')?.valueReference?.reference ?? '';
        bookedSlots.push(slotRef);
        attempt++;
        if (attempt === 1) {
          return HttpResponse.json(
            {
              resourceType: 'OperationOutcome',
              issue: [
                {
                  severity: 'error',
                  code: 'conflict',
                  diagnostics: 'Giờ khám này không còn trống.',
                  details: { coding: [{ code: 'slot-unavailable' }] },
                },
              ],
              extension: [
                {
                  url: 'https://shp.example.org/fhir/StructureDefinition/suggested-slots',
                  extension: [
                    {
                      url: 'slot',
                      extension: [
                        { url: 'reference', valueReference: { reference: 'Slot/s-alt-1' } },
                        { url: 'practitioner', valueReference: { reference: 'Practitioner/pr-001' } },
                        { url: 'start', valueInstant: '2026-11-05T02:30:00Z' },
                        { url: 'end', valueInstant: '2026-11-05T03:00:00Z' },
                      ],
                    },
                    {
                      url: 'slot',
                      extension: [
                        { url: 'reference', valueReference: { reference: 'Slot/s-alt-2' } },
                        { url: 'practitioner', valueReference: { reference: 'Practitioner/pr-002' } },
                        { url: 'start', valueInstant: '2026-11-06T03:00:00Z' },
                        { url: 'end', valueInstant: '2026-11-06T03:30:00Z' },
                      ],
                    },
                  ],
                },
              ],
            },
            { status: 409 },
          );
        }
        return HttpResponse.json(
          {
            resourceType: 'Appointment',
            id: 'a-alt-1',
            meta: { versionId: '1' },
            status: 'booked',
            start: '2026-11-06T03:00:00Z',
            end: '2026-11-06T03:30:00Z',
          },
          { status: 201 },
        );
      }),
    );

    await goToConfirmStep(user);
    await user.click(screen.getByRole('button', { name: 'Đặt lịch' }));

    expect(await screen.findByText('Giờ này vừa có người đặt. Các giờ trống gần nhất:')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: '09:30 · 05/11/2026' })).toBeInTheDocument();
    const otherDocBtn = screen.getByRole('button', { name: /10:00 · 06\/11\/2026 · BS\. Phạm Thu Trang/ });
    expect(otherDocBtn).toBeInTheDocument();

    await user.click(otherDocBtn);
    expect(screen.queryByText('Giờ khám này không còn trống.')).not.toBeInTheDocument();
    expect(screen.getByText('BS. Phạm Thu Trang')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Đặt lịch' }));
    expect(await screen.findByText('Đặt lịch thành công')).toBeInTheDocument();
    expect(bookedSlots[1]).toBe('Slot/s-alt-2');
    expect(keys[1]).not.toBe(keys[0]);
  });

  it('shows fallback guidance on 409 when no alternative slots are returned', async () => {
    const user = userEvent.setup();
    server.use(
      http.post('/fhir/Appointment/$book', () =>
        HttpResponse.json(
          {
            resourceType: 'OperationOutcome',
            issue: [
              {
                severity: 'error',
                code: 'conflict',
                diagnostics: 'Giờ khám này không còn trống.',
                details: { coding: [{ code: 'slot-unavailable' }] },
              },
            ],
          },
          { status: 409 },
        ),
      ),
    );

    await goToConfirmStep(user);
    await user.click(screen.getByRole('button', { name: 'Đặt lịch' }));

    expect(
      await screen.findByText(
        'Hiện không còn giờ trống thay thế trong 30 ngày tới. Vui lòng quay lại chọn ngày hoặc bác sĩ khác.',
      ),
    ).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Chọn giờ khác' }));
    expect(await screen.findByRole('listbox', { name: 'Giờ còn trống' })).toBeInTheDocument();
  });

  it('handles 422 max-future-appointments (BR-03) with a link to My appointments', async () => {
    const user = userEvent.setup();
    // Add two more upcoming appointments for p-001 so the mock handler returns 422 max-future-appointments.
    const existing = mockDb().appointments.find((a) => a.id === 'a-001')!;
    mockDb().appointments.push({ ...existing, id: 'a-extra-1' }, { ...existing, id: 'a-extra-2' });

    await goToConfirmStep(user);
    await user.click(screen.getByRole('button', { name: 'Đặt lịch' }));

    expect(await screen.findByText('Bạn đã có 3 lịch hẹn sắp tới.')).toBeInTheDocument();
    expect(screen.getByText('Đã đạt giới hạn 3 lịch hẹn sắp tới')).toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'Xem lịch hẹn của tôi' })).toHaveAttribute('href', '/appointments');
  });

  it('handles 422 outside-booking-window (BR-04) and allows going back to pick another date', async () => {
    const user = userEvent.setup();
    server.use(
      http.post('/fhir/Appointment/$book', () =>
        HttpResponse.json(
          {
            resourceType: 'OperationOutcome',
            issue: [
              {
                severity: 'error',
                code: 'business-rule',
                diagnostics: 'Chỉ đặt được lịch trong 30 ngày tới.',
                details: { coding: [{ code: 'outside-booking-window' }] },
              },
            ],
          },
          { status: 422 },
        ),
      ),
    );

    await goToConfirmStep(user);
    await user.click(screen.getByRole('button', { name: 'Đặt lịch' }));

    expect(await screen.findByText('Chỉ đặt được lịch trong 30 ngày tới.')).toBeInTheDocument();
    expect(screen.getByText('Ngoài phạm vi đặt lịch 30 ngày')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Chọn ngày khác' }));
    expect(await screen.findByLabelText('Ngày khám')).toBeInTheDocument();
  });

  it('defaults step 2 to "Tất cả bác sĩ" and displays free slots of all doctors in the specialty on that day', async () => {
    const user = userEvent.setup();
    renderApp('/book?specialty=cardiology', 'patient');

    // Immediately shows free slots grouped by both cardiology doctors without requiring a manual doctor selection first
    expect((await screen.findAllByText('BS. Lê Minh Quân')).length).toBeGreaterThan(0);
    expect(screen.getAllByText('BS. Phạm Thu Trang').length).toBeGreaterThan(0);
    const options = await screen.findAllByRole('option');
    expect(options.length).toBeGreaterThan(5);

    // Clicking a slot resolves the owning doctor automatically on Step 3 confirmation summary
    await user.click(options[0]!);
    await user.click(screen.getByRole('button', { name: 'Tiếp tục' }));
    expect(await screen.findByRole('button', { name: 'Đặt lịch' })).toBeInTheDocument();
    expect(screen.getByText(/BS\. (Lê Minh Quân|Phạm Thu Trang)/)).toBeInTheDocument();
  });
});
