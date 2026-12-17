import { Alert, Button, Text } from '@mantine/core';
import { useTranslation } from 'react-i18next';

/** Shown after a 412 until the current version is read: confirming stays disabled until a read succeeds. */
export function ConflictReloadAlert(props: { readonly loading: boolean; readonly onRetry: () => void }) {
  const { t } = useTranslation();
  return (
    <Alert color="orange" mb="md">
      <Text size="sm">{t(props.loading ? 'appt.refreshing' : 'appt.refreshFailed')}</Text>
      <Button size="xs" variant="light" mt="xs" loading={props.loading} onClick={props.onRetry}>
        {t('common.retry')}
      </Button>
    </Alert>
  );
}
