import { screen } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { resetDirectoryLookupLimiter } from '@/hooks/useDirectoryNames';
import { resetMockDb } from '@/mocks/handlers';
import { server } from '@/mocks/server';
import { renderApp } from '@/test/render';

beforeEach(() => {
  vi.useFakeTimers({ toFake: ['Date'] });
  vi.setSystemTime(new Date(2026, 10, 4, 9, 0, 0));
  resetMockDb();
  resetDirectoryLookupLimiter();
});

afterEach(() => {
  resetDirectoryLookupLimiter();
  vi.useRealTimers();
});

describe('EncountersPage practitioner names', () => {
  it('shows loading text while practitioner directory loads and neutral text when unknown, never BS #id', async () => {
    let releasePractitioners!: () => void;
    const gate = new Promise<void>((resolve) => {
      releasePractitioners = resolve;
    });

    server.use(
      http.get('/fhir/Encounter', () =>
        HttpResponse.json({
          resourceType: 'Bundle',
          type: 'searchset',
          entry: [
            {
              resource: {
                resourceType: 'Encounter',
                id: 'e-unknown-doc',
                status: 'in-progress',
                class: { code: 'AMB' },
                subject: { reference: 'Patient/p-001', display: 'Nguyễn Thị Lan' },
                participant: [{ individual: { reference: 'Practitioner/00000000-0000-0000-0000-000000000099' } }],
                period: { start: '2026-11-04T09:00:00+07:00' },
              },
            },
          ],
        }),
      ),
      http.get('/fhir/Practitioner', async () => {
        await gate;
        return HttpResponse.json({ resourceType: 'Bundle', type: 'searchset', entry: [] });
      }),
    );

    renderApp('/encounters?patient=p-001', 'nurse');

    expect(await screen.findByText('Đang tải tên bác sĩ…')).toBeInTheDocument();
    expect(screen.queryByText(/BS #/)).not.toBeInTheDocument();

    releasePractitioners();
    expect(await screen.findByText('Chưa cập nhật bác sĩ')).toBeInTheDocument();
    expect(screen.queryByText(/BS #/)).not.toBeInTheDocument();
  });
});
