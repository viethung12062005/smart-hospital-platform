import { screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { beforeEach, describe, expect, it } from 'vitest';
import i18n from '@/i18n';
import { resetMockDb } from '@/mocks/handlers';
import { server } from '@/mocks/server';
import { renderApp } from '@/test/render';

beforeEach(async () => {
  resetMockDb();
  await i18n.changeLanguage('vi');
});

describe('NotificationPreferencesPage', () => {
  it('offers only enabled channels (email only) in Vietnamese and saves preferences', async () => {
    let savedBody: unknown;
    let savedIfMatch: string | null = null;
    server.use(
      http.put('/api/v1/notifications/preferences', async ({ request }) => {
        savedBody = await request.clone().json();
        savedIfMatch = request.headers.get('If-Match');
        return HttpResponse.json(
          { channels: ['email'], locale: 'vi', quietHours: { start: '22:00', end: '07:00' }, version: 1 },
          { headers: { ETag: 'W/"1"' } },
        );
      }),
    );

    const user = userEvent.setup();
    renderApp('/notifications/preferences', 'patient');

    expect(await screen.findByText('Cài đặt thông báo')).toBeInTheDocument();
    const emailBox = await screen.findByRole('checkbox', { name: 'Email' });
    expect(emailBox).toBeChecked();
    expect(screen.queryByRole('checkbox', { name: /Push/i })).not.toBeInTheDocument();
    expect(screen.queryByRole('checkbox', { name: /SMS/i })).not.toBeInTheDocument();

    await user.click(screen.getByRole('switch', { name: /Khung giờ yên lặng/i }));
    await user.click(screen.getByRole('button', { name: 'Lưu' }));

    await waitFor(() => expect(savedIfMatch).toBe('W/"0"'));
    expect(savedBody).toEqual({
      channels: ['email'],
      locale: 'vi',
      quietHours: { start: '22:00', end: '07:00' },
    });
  });

  it('offers only enabled channels in English and shows fallback notice for legacy disabled preferences without rewriting', async () => {
    await i18n.changeLanguage('en');
    let putCalls = 0;
    server.use(
      http.get('/api/v1/notifications/channels', () => HttpResponse.json({ enabledChannels: ['email'] })),
      http.get('/api/v1/notifications/preferences', () =>
        HttpResponse.json({ channels: ['push'], locale: 'en', version: 3 }, { headers: { ETag: 'W/"3"' } }),
      ),
      http.put('/api/v1/notifications/preferences', () => {
        putCalls++;
        return HttpResponse.json({ channels: ['email'], locale: 'en', version: 4 }, { headers: { ETag: 'W/"4"' } });
      }),
    );

    renderApp('/notifications/preferences', 'patient');

    expect(await screen.findByText('Notification preferences')).toBeInTheDocument();
    expect(await screen.findByRole('checkbox', { name: 'Email' })).toBeChecked();
    expect(screen.queryByRole('checkbox', { name: /Push/i })).not.toBeInTheDocument();
    expect(screen.queryByRole('checkbox', { name: /SMS/i })).not.toBeInTheDocument();
    expect(
      await screen.findByText(
        /Your previously saved channel is currently disabled\. Notifications automatically fall back to email/i,
      ),
    ).toBeInTheDocument();
    expect(putCalls).toBe(0);
  });
});
