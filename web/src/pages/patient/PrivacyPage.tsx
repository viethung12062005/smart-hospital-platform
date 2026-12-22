import { Alert, Badge, Button, Group, List, Modal, Stack, Switch, Table, Text } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { ApiError } from '@/api/client';
import {
  AI_PROCESSING_PURPOSE,
  CURRENT_TERMS_VERSION,
  getPatientConsents,
  recordPatientConsent,
  type ConsentStatus,
} from '@/api/consents';
import { formatDateTime } from '@/api/fhir';
import { useAuth } from '@/auth/useAuth';
import { Card, EmptyState, Loading, PageHeader, ProblemAlert } from '@/components/ui';

function patientIdFromFhirUser(fhirUser?: string): string | undefined {
  if (!fhirUser) return undefined;
  return fhirUser.startsWith('Patient/') ? fhirUser.slice('Patient/'.length) : fhirUser;
}

export function PrivacyPage() {
  const { t } = useTranslation();
  const { user } = useAuth();
  const queryClient = useQueryClient();
  const patientId = patientIdFromFhirUser(user?.fhirUser);

  const [confirmWithdrawOpen, setConfirmWithdrawOpen] = useState(false);

  const consentsQuery = useQuery({
    queryKey: ['patient-consents', patientId],
    queryFn: () => getPatientConsents(patientId!),
    enabled: Boolean(patientId),
  });

  const currentRecord = consentsQuery.data?.data.current['ai-processing'] ?? null;
  const isGranted = currentRecord?.status === 'granted';
  const currentEtag = consentsQuery.data?.etag ?? `W/"${currentRecord?.version ?? 0}"`;
  const history = consentsQuery.data?.data.history ?? [];

  const updateMutation = useMutation({
    mutationFn: (status: ConsentStatus) =>
      recordPatientConsent(
        patientId!,
        {
          purpose: AI_PROCESSING_PURPOSE,
          status,
          termsVersion: CURRENT_TERMS_VERSION,
        },
        currentEtag,
      ),
    onSuccess: (_res, status) => {
      setConfirmWithdrawOpen(false);
      notifications.show({
        color: status === 'granted' ? 'teal' : 'blue',
        message: status === 'granted' ? t('privacy.grantSuccess') : t('privacy.withdrawSuccess'),
      });
      void queryClient.invalidateQueries({ queryKey: ['patient-consents', patientId] });
    },
    onError: (err) => {
      setConfirmWithdrawOpen(false);
      if (err instanceof ApiError && err.status === 412) {
        notifications.show({ color: 'yellow', message: t('privacy.conflictReload') });
        void queryClient.invalidateQueries({ queryKey: ['patient-consents', patientId] });
      }
    },
  });

  function handleToggle(checked: boolean) {
    if (updateMutation.isPending) return;
    if (checked) {
      updateMutation.mutate('granted');
    } else {
      setConfirmWithdrawOpen(true);
    }
  }

  const statusBadge = isGranted
    ? { color: 'teal', label: t('privacy.aiStatusGranted') }
    : currentRecord?.status === 'withdrawn'
      ? { color: 'gray', label: t('privacy.aiStatusWithdrawn') }
      : { color: 'gray', label: t('privacy.aiStatusNotGranted') };

  return (
    <div className="shp-page">
      <PageHeader title={t('privacy.title')} sub={t('privacy.sub')} />

      {!patientId ? (
        <EmptyState title={t('common.noData')} />
      ) : consentsQuery.isLoading ? (
        <Loading />
      ) : (
        <Stack gap="lg">
          <ProblemAlert error={consentsQuery.error ?? updateMutation.error} />

          <Card
            title={t('privacy.aiCardTitle')}
            actions={
              <Badge color={statusBadge.color} variant="light">
                {statusBadge.label}
              </Badge>
            }
          >
            <Stack gap="md">
              <Switch
                checked={isGranted}
                disabled={updateMutation.isPending}
                onChange={(event) => handleToggle(event.currentTarget.checked)}
                label={t('privacy.aiToggleLabel')}
                aria-label={t('privacy.aiToggleLabel')}
              />

              <Text size="xs" c="dimmed">
                {t('privacy.termsVersion', { version: currentRecord?.termsVersion ?? CURRENT_TERMS_VERSION })}
              </Text>

              <Alert color="blue" variant="light" title={t('privacy.scopeTitle')}>
                <List size="sm" spacing="xs">
                  <List.Item>{t('privacy.scopeSummary')}</List.Item>
                  <List.Item>{t('privacy.externalProvider')}</List.Item>
                  <List.Item>{t('privacy.retention')}</List.Item>
                  <List.Item>{t('privacy.careUnaffected')}</List.Item>
                </List>
              </Alert>
            </Stack>
          </Card>

          <Card title={t('privacy.historyTitle')}>
            {history.length === 0 ? (
              <EmptyState title={t('privacy.historyEmpty')} />
            ) : (
              <Table.ScrollContainer minWidth={560}>
                <Table striped highlightOnHover aria-label={t('privacy.historyTitle')}>
                  <Table.Thead>
                    <Table.Tr>
                      <Table.Th>{t('privacy.colTime')}</Table.Th>
                      <Table.Th>{t('privacy.colVersion')}</Table.Th>
                      <Table.Th>{t('privacy.colTerms')}</Table.Th>
                      <Table.Th>{t('privacy.colAction')}</Table.Th>
                      <Table.Th>{t('privacy.colActor')}</Table.Th>
                    </Table.Tr>
                  </Table.Thead>
                  <Table.Tbody>
                    {history.map((item) => (
                      <Table.Tr key={item.consentId}>
                        <Table.Td>{formatDateTime(item.recordedAt)}</Table.Td>
                        <Table.Td>v{item.version}</Table.Td>
                        <Table.Td>{item.termsVersion}</Table.Td>
                        <Table.Td>
                          <Badge color={item.status === 'granted' ? 'teal' : 'gray'} variant="light">
                            {item.status === 'granted' ? t('privacy.actionGranted') : t('privacy.actionWithdrawn')}
                          </Badge>
                        </Table.Td>
                        <Table.Td>
                          {item.relationship === 'guardian' ? t('privacy.actorGuardian') : t('privacy.actorSelf')}
                        </Table.Td>
                      </Table.Tr>
                    ))}
                  </Table.Tbody>
                </Table>
              </Table.ScrollContainer>
            )}
          </Card>
        </Stack>
      )}

      <Modal
        opened={confirmWithdrawOpen}
        onClose={() => setConfirmWithdrawOpen(false)}
        title={t('privacy.confirmWithdrawTitle')}
        centered
      >
        <Stack gap="md">
          <Text size="sm">{t('privacy.confirmWithdrawBody')}</Text>
          <Group justify="flex-end">
            <Button variant="default" onClick={() => setConfirmWithdrawOpen(false)}>
              {t('common.cancel')}
            </Button>
            <Button
              color="red"
              loading={updateMutation.isPending}
              onClick={() => updateMutation.mutate('withdrawn')}
            >
              {t('privacy.confirmWithdrawAction')}
            </Button>
          </Group>
        </Stack>
      </Modal>
    </div>
  );
}
