import {
  Alert,
  Anchor,
  Button,
  Checkbox,
  Group,
  Radio,
  SimpleGrid,
  Stack,
  Switch,
  Text,
  TextInput,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { IconInfoCircle } from '@tabler/icons-react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useState, type FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import { getMe, getPatientWithVersion } from '@/api/clinical';
import { ApiError } from '@/api/client';
import {
  getEnabledNotificationChannels,
  getNotificationPreferences,
  saveNotificationPreferences,
  type NotificationChannel,
  type VersionedNotificationPreferences,
} from '@/api/notifications';
import { BackBar, Card, Loading, PageHeader, ProblemAlert } from '@/components/ui';
import { currentLang } from '@/i18n';

const TIME_RE = /^([01]\d|2[0-3]):[0-5]\d$/;

/** Notification preferences screen: offers only currently enabled channels (default email), in VI and EN. */
export function NotificationPreferencesPage() {
  const { t } = useTranslation();
  const enabledQuery = useQuery({
    queryKey: ['notification-channels'],
    queryFn: getEnabledNotificationChannels,
  });
  const prefsQuery = useQuery({
    queryKey: ['notification-preferences'],
    queryFn: getNotificationPreferences,
  });
  const meQuery = useQuery({
    queryKey: ['me'],
    queryFn: getMe,
  });
  const patientId = meQuery.data?.fhirUser?.startsWith('Patient/') ? meQuery.data.fhirUser.split('/')[1] : undefined;
  const patientQuery = useQuery({
    queryKey: ['patient-versioned', patientId],
    queryFn: () => getPatientWithVersion(patientId!),
    enabled: Boolean(patientId),
  });

  const missingEmail =
    Boolean(patientQuery.data) &&
    !patientQuery.data?.patient.telecom?.some((x) => x.system === 'email' && Boolean(x.value?.trim()));

  const loading = enabledQuery.isLoading || prefsQuery.isLoading;
  const error = enabledQuery.error ?? prefsQuery.error;

  return (
    <div className="shp-page">
      <BackBar to="/profile" label={t('nav.profile')} />
      <PageHeader title={t('notificationPrefs.title')} sub={t('notificationPrefs.sub')} />
      <ProblemAlert error={error} />
      {loading ? (
        <Loading />
      ) : (
        enabledQuery.data &&
        prefsQuery.data && (
          <PreferencesForm
            key={prefsQuery.data.etag}
            enabledChannels={enabledQuery.data}
            loaded={prefsQuery.data}
            missingEmail={missingEmail}
          />
        )
      )}
    </div>
  );
}

function PreferencesForm({
  enabledChannels,
  loaded,
  missingEmail,
}: {
  readonly enabledChannels: readonly NotificationChannel[];
  readonly loaded: VersionedNotificationPreferences;
  readonly missingEmail: boolean;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();

  const saved = loaded.preferences;
  const enabledSavedChannels = (saved?.channels ?? []).filter((ch) => enabledChannels.includes(ch));
  const disabledSavedChannels = (saved?.channels ?? []).filter((ch) => !enabledChannels.includes(ch));
  const noEnabledSavedChannel = Boolean(saved && saved.channels.length > 0 && enabledSavedChannels.length === 0);
  const initialSelected: NotificationChannel[] = saved ? enabledSavedChannels : [...enabledChannels];

  const [selectedChannels, setSelectedChannels] = useState<NotificationChannel[]>(initialSelected);
  const [locale, setLocale] = useState<'vi' | 'en'>(saved?.locale ?? (currentLang() === 'en' ? 'en' : 'vi'));
  const [quietEnabled, setQuietEnabled] = useState<boolean>(Boolean(saved?.quietHours));
  const [quietStart, setQuietStart] = useState<string>(saved?.quietHours?.start ?? '22:00');
  const [quietEnd, setQuietEnd] = useState<string>(saved?.quietHours?.end ?? '07:00');
  const [validationError, setValidationError] = useState<string | undefined>();

  const saveMut = useMutation({
    mutationFn: () =>
      saveNotificationPreferences(
        {
          channels: selectedChannels,
          locale,
          ...(quietEnabled ? { quietHours: { start: quietStart.trim(), end: quietEnd.trim() } } : {}),
        },
        loaded.etag,
      ),
    onSuccess: (updated) => {
      queryClient.setQueryData(['notification-preferences'], updated);
      notifications.show({ color: 'teal', message: t('notificationPrefs.saved') });
    },
    onError: (err) => {
      if (err instanceof ApiError && err.status === 412) {
        void queryClient.invalidateQueries({ queryKey: ['notification-preferences'] });
      }
    },
  });

  function toggleChannel(channel: NotificationChannel, checked: boolean): void {
    setValidationError(undefined);
    setSelectedChannels((prev) => {
      if (checked) {
        return prev.includes(channel) ? prev : [...prev, channel];
      }
      return prev.filter((c) => c !== channel);
    });
  }

  function submit(e: FormEvent): void {
    e.preventDefault();
    if (selectedChannels.length === 0) {
      setValidationError(t('notificationPrefs.errChannelRequired'));
      return;
    }
    if (quietEnabled) {
      if (!TIME_RE.test(quietStart.trim()) || !TIME_RE.test(quietEnd.trim())) {
        setValidationError(t('notificationPrefs.errQuietFormat'));
        return;
      }
      if (quietStart.trim() === quietEnd.trim()) {
        setValidationError(t('notificationPrefs.errQuietSame'));
        return;
      }
    }
    setValidationError(undefined);
    saveMut.mutate();
  }

  return (
    <Card title={t('notificationPrefs.cardTitle')}>
      <form onSubmit={submit} noValidate>
        <Stack gap="md" maw={560}>
          {missingEmail && enabledChannels.includes('email') && (
            <Alert color="yellow" variant="light" icon={<IconInfoCircle size={18} />}>
              <Stack gap={4}>
                <Text size="sm">{t('notificationPrefs.missingEmailNotice')}</Text>
                <Anchor component={Link} to="/profile" size="sm" fw={600}>
                  {t('notificationPrefs.missingEmailAction')}
                </Anchor>
              </Stack>
            </Alert>
          )}

          {noEnabledSavedChannel && (
            <Alert color="yellow" variant="light" icon={<IconInfoCircle size={18} />}>
              {t('notificationPrefs.noEnabledChannelNotice')}
            </Alert>
          )}

          {!noEnabledSavedChannel && disabledSavedChannels.length > 0 && (
            <Alert color="blue" variant="light" icon={<IconInfoCircle size={18} />}>
              {t('notificationPrefs.disabledChannelNotice')}
            </Alert>
          )}

          <Stack gap="xs">
            <Text fw={600} size="sm">
              {t('notificationPrefs.channelsLabel')}
            </Text>
            <Text size="xs" c="dimmed">
              {t('notificationPrefs.channelsHint')}
            </Text>
            {enabledChannels.map((ch) => (
              <Checkbox
                key={ch}
                label={t(`notificationPrefs.channel.${ch}`)}
                checked={selectedChannels.includes(ch)}
                disabled={enabledChannels.length === 1 && selectedChannels.includes(ch)}
                onChange={(e) => toggleChannel(ch, e.currentTarget.checked)}
              />
            ))}
          </Stack>

          <Radio.Group
            label={t('notificationPrefs.localeLabel')}
            value={locale}
            onChange={(v) => setLocale(v === 'en' ? 'en' : 'vi')}
          >
            <Group mt={4}>
              <Radio value="vi" label={t('notificationPrefs.locale.vi')} />
              <Radio value="en" label={t('notificationPrefs.locale.en')} />
            </Group>
          </Radio.Group>

          <Stack gap="xs">
            <Switch
              label={t('notificationPrefs.quietHoursLabel')}
              description={t('notificationPrefs.quietHoursHint')}
              checked={quietEnabled}
              onChange={(e) => {
                setQuietEnabled(e.currentTarget.checked);
                setValidationError(undefined);
              }}
            />
            {quietEnabled && (
              <SimpleGrid cols={{ base: 1, sm: 2 }}>
                <TextInput
                  label={t('notificationPrefs.quietStart')}
                  placeholder="22:00"
                  value={quietStart}
                  onChange={(e) => {
                    setQuietStart(e.currentTarget.value);
                    setValidationError(undefined);
                  }}
                />
                <TextInput
                  label={t('notificationPrefs.quietEnd')}
                  placeholder="07:00"
                  value={quietEnd}
                  onChange={(e) => {
                    setQuietEnd(e.currentTarget.value);
                    setValidationError(undefined);
                  }}
                />
              </SimpleGrid>
            )}
          </Stack>

          {validationError && (
            <Alert color="red" variant="light">
              {validationError}
            </Alert>
          )}

          <ProblemAlert error={saveMut.error} />

          <Group>
            <Button type="submit" loading={saveMut.isPending}>
              {t('common.save')}
            </Button>
          </Group>
        </Stack>
      </form>
    </Card>
  );
}
