import { ApiError, apiRequest } from './client';

export type NotificationChannel = 'email' | 'push' | 'sms';

export interface QuietHours {
  readonly start: string;
  readonly end: string;
}

export interface NotificationPreferences {
  readonly channels: readonly NotificationChannel[];
  readonly locale: 'vi' | 'en';
  readonly quietHours?: QuietHours | null;
  readonly version: number;
}

export interface VersionedNotificationPreferences {
  readonly preferences: NotificationPreferences | null;
  readonly etag: string;
}

export interface SaveNotificationPreferencesInput {
  readonly channels: readonly NotificationChannel[];
  readonly locale: 'vi' | 'en';
  readonly quietHours?: QuietHours;
}

/** N10: read the channels currently enabled by the notification service (default email only). */
export async function getEnabledNotificationChannels(): Promise<readonly NotificationChannel[]> {
  const { data } = await apiRequest<{ enabledChannels: NotificationChannel[] }>('/api/v1/notifications/channels');
  return data.enabledChannels;
}

/** N3: read the caller's saved notification preferences. Returns null with W/"0" if never saved (404). */
export async function getNotificationPreferences(): Promise<VersionedNotificationPreferences> {
  try {
    const { data, etag } = await apiRequest<NotificationPreferences>('/api/v1/notifications/preferences');
    return { preferences: data, etag: etag ?? `W/"${data.version}"` };
  } catch (error) {
    if (error instanceof ApiError && error.status === 404) {
      return { preferences: null, etag: 'W/"0"' };
    }
    throw error;
  }
}

/** N4: save the caller's notification preferences with optimistic concurrency (If-Match). */
export async function saveNotificationPreferences(
  input: SaveNotificationPreferencesInput,
  ifMatch: string,
): Promise<VersionedNotificationPreferences> {
  const { data, etag } = await apiRequest<NotificationPreferences>('/api/v1/notifications/preferences', {
    method: 'PUT',
    headers: { 'If-Match': ifMatch },
    body: {
      channels: input.channels,
      locale: input.locale,
      ...(input.quietHours ? { quietHours: input.quietHours } : {}),
    },
  });
  return { preferences: data, etag: etag ?? `W/"${data.version}"` };
}
