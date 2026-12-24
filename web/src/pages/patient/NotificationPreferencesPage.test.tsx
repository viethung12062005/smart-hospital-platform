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

  it('shows no-reminders notice and leaves email unchecked when saved preferences name only disabled channels', async () => {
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

    const user = userEvent.setup();
    renderApp('/notifications/preferences', 'patient');

    expect(await screen.findByText('Notification preferences')).toBeInTheDocument();
    const emailBox = await screen.findByRole('checkbox', { name: 'Email' });
    expect(emailBox).not.toBeChecked();
    expect(screen.queryByRole('checkbox', { name: /Push/i })).not.toBeInTheDocument();
    expect(screen.queryByRole('checkbox', { name: /SMS/i })).not.toBeInTheDocument();
    expect(await screen.findByText(/no reminders will be sent until you choose email/i)).toBeInTheDocument();
    expect(putCalls).toBe(0);

    // Patient explicitly chooses email and saves.
    await user.click(emailBox);
    expect(emailBox).toBeChecked();
    await user.click(screen.getByRole('button', { name: 'Save' }));
    await waitFor(() => expect(putCalls).toBe(1));
  });

  it('shows a non-blocking banner linking to /profile when the patient has no email on file', async () => {
    await i18n.changeLanguage('en');
    server.use(
      http.get('/api/v1/me', () =>
        HttpResponse.json({ sub: 'phone-only-user', roles: ['patient'], fhirUser: 'Patient/p-phone-only' }),
      ),
      http.get('/fhir/Patient/p-phone-only', () =>
        HttpResponse.json({
          resourceType: 'Patient',
          id: 'p-phone-only',
          telecom: [{ system: 'phone', value: '+84901234567' }],
        }),
      ),
      http.put('/api/v1/notifications/preferences', () =>
        HttpResponse.json({ channels: ['email'], locale: 'en', version: 1 }, { headers: { ETag: 'W/"1"' } }),
      ),
    );

    const user = userEvent.setup();
    renderApp('/notifications/preferences', 'patient');

    expect(await screen.findByText(/no email address on file/i)).toBeInTheDocument();
    const profileLinks = screen.getAllByRole('link', { name: /add an email in my profile/i });
    expect(profileLinks[0]).toHaveAttribute('href', '/profile');

    // Non-blocking: saving still succeeds.
    await user.click(screen.getByRole('button', { name: 'Save' }));
    expect(await screen.findByText('Notification preferences saved.')).toBeInTheDocument();
  });

  it('does not show missing-email banner when the patient already has an email on file', async () => {
    await i18n.changeLanguage('en');
    server.use(
      http.get('/api/v1/me', () =>
        HttpResponse.json({ sub: 'email-user', roles: ['patient'], fhirUser: 'Patient/p-has-email' }),
      ),
      http.get('/fhir/Patient/p-has-email', () =>
        HttpResponse.json({
          resourceType: 'Patient',
          id: 'p-has-email',
          telecom: [
            { system: 'phone', value: '+84901234567' },
            { system: 'email', value: 'patient@example.test' },
          ],
        }),
      ),
    );

    renderApp('/notifications/preferences', 'patient');

    expect(await screen.findByText('Notification preferences')).toBeInTheDocument();
    await waitFor(() => expect(screen.queryByText(/no email address on file/i)).not.toBeInTheDocument());
  });
});
