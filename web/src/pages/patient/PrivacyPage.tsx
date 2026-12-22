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
import { getMe, listMyProfiles } from '@/api/clinical';
import { formatDateTime, refId } from '@/api/fhir';
import { Card, EmptyState, Loading, PageHeader, ProblemAlert } from '@/components/ui';

/** A failed load says nothing about the consent state: show only the error and a way to try again. */
function LoadError({ error, onRetry }: { readonly error: unknown; readonly onRetry: () => void }) {
  const { t } = useTranslation();
  return (
    <>
      <ProblemAlert error={error} />
      <Button variant="default" onClick={onRetry}>
        {t('common.retry')}
      </Button>
    </>
  );
}

/**
 * Consent for AI processing (UC-39, AC-CS.1): the patient's own, and that of children the account is guardian of.
 * The patient id comes from GET /me, as on the other patient pages: the Keycloak token carries no fhirUser claim.
 */
export function PrivacyPage() {
  const { t } = useTranslation();
  const [selectedId, setSelectedId] = useState<string | undefined>();
  const me = useQuery({ queryKey: ['me'], queryFn: getMe });
  const ownPatientId = me.data?.fhirUser?.startsWith('Patient/') ? refId(me.data.fhirUser) : undefined;
  // Only a guardian may manage another patient's consent; the API refuses an adult's proxy (15 §8).
  const childIds = (me.data?.linkedProfiles ?? [])
    .filter((l) => l.relationship === 'guardian')
    .map((l) => l.patientId.replace(/^Patient\//, ''));
  const profiles = useQuery({
    queryKey: ['my-profiles'],
    queryFn: listMyProfiles,
    enabled: childIds.length > 0,
  });
  const patientId = selectedId && childIds.includes(selectedId) ? selectedId : ownPatientId;

  return (
    <div className="shp-page">
      <PageHeader title={t('privacy.title')} sub={t('privacy.sub')} />
      {me.isPending ? (
        <Loading />
      ) : !me.data ? (
        <LoadError error={me.error} onRetry={() => void me.refetch()} />
      ) : !patientId ? (
        <EmptyState title={t('common.noData')} />
      ) : (
        <>
          {childIds.length > 0 && (
            <Group gap={6} mb="md" role="group" aria-label={t('privacy.profileLabel')}>
              {[ownPatientId, ...childIds].map((id) => (
                <Button
                  key={id}
                  size="xs"
                  variant={id === patientId ? 'filled' : 'default'}
                  aria-pressed={id === patientId}
                  onClick={() => setSelectedId(id)}
                >
                  {id === ownPatientId
                    ? t('relatives.rel.self')
                    : (profiles.data?.find((p) => p.patientId.replace(/^Patient\//, '') === id)?.displayName ?? id)}
                </Button>
              ))}
            </Group>
          )}
          <ConsentPanel key={patientId} patientId={patientId} />
        </>
      )}
    </div>
  );
}

function ConsentPanel({ patientId }: { readonly patientId: string }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();

  const [confirmWithdrawOpen, setConfirmWithdrawOpen] = useState(false);

  const consentsQuery = useQuery({
    queryKey: ['patient-consents', patientId],
    queryFn: () => getPatientConsents(patientId),
  });

  const currentRecord = consentsQuery.data?.data.current['ai-processing'] ?? null;
  const isGranted = currentRecord?.status === 'granted';
  const currentEtag = consentsQuery.data?.etag ?? `W/"${currentRecord?.version ?? 0}"`;
  const history = consentsQuery.data?.data.history ?? [];

  const updateMutation = useMutation({
    mutationFn: (status: ConsentStatus) =>
      recordPatientConsent(
        patientId,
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
    <>
      {consentsQuery.isPending ? (
        <Loading />
      ) : !consentsQuery.data ? (
        <LoadError error={consentsQuery.error} onRetry={() => void consentsQuery.refetch()} />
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
    </>
  );
}
