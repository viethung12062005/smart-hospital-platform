import { Alert, Button, Group, Modal, Select, Stack, Tabs, Text } from '@mantine/core';
import type { Appointment } from '@medplum/fhirtypes';
import { notifications } from '@mantine/notifications';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import dayjs from 'dayjs';
import { useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import { getMe } from '@/api/clinical';
import { ApiError, isClientError, newIdempotencyKey } from '@/api/client';
import { cancelAppointment, getAppointment, participantName, searchAppointments } from '@/api/scheduling';
import { CANCEL_REASONS, specialtyName } from '@/api/terminology';
import { VN_TIMEZONE } from '@/api/vnTime';
import { Card, EmptyState, Loading, PageHeader, ProblemAlert, StatusChip } from '@/components/ui';
import { RescheduleModal } from './RescheduleModal';

// Reasons a patient may pick when self-cancelling (other reasons are for the system/staff use).
const PATIENT_REASONS = CANCEL_REASONS.filter((r) => ['patient-request', 'other'].includes(r.code));

function formatVnDateTime(value: string | undefined): string {
  return value ? dayjs(value).tz(VN_TIMEZONE).format('HH:mm · DD/MM/YYYY') : '';
}

function cancelReasonDisplay(appt: Appointment): string | undefined {
  const code = appt.cancelationReason?.coding?.[0]?.code;
  if (!code) return undefined;
  return CANCEL_REASONS.find((r) => r.code === code)?.display ?? code;
}

export function MyAppointmentsPage() {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [tab, setTab] = useState<string | null>('upcoming');
  const [viewingId, setViewingId] = useState<string | undefined>();
  const [rescheduling, setRescheduling] = useState<Appointment | undefined>();
  const [cancelling, setCancelling] = useState<Appointment | undefined>();
  const [reason, setReason] = useState<string | null>('patient-request');
  const idemKey = useRef<string | undefined>(undefined);
  const cancelSubmitting = useRef(false);

  const me = useQuery({ queryKey: ['me'], queryFn: getMe });
  const appts = useQuery({
    queryKey: ['appointments', me.data?.fhirUser],
    queryFn: () => searchAppointments({ patient: me.data?.fhirUser }),
    enabled: !!me.data?.fhirUser,
  });

  const detail = useQuery({
    queryKey: ['appointment', viewingId],
    queryFn: () => getAppointment(viewingId!),
    enabled: !!viewingId,
  });

  const cancel = useMutation({
    mutationFn: () => {
      idemKey.current ??= newIdempotencyKey();
      return cancelAppointment(cancelling!, reason ?? 'patient-request', idemKey.current);
    },
    onSuccess: () => {
      notifications.show({ color: 'teal', message: t('appt.cancelled') });
      setCancelling(undefined);
      idemKey.current = undefined;
      void queryClient.invalidateQueries({ queryKey: ['appointments'] });
      void queryClient.invalidateQueries({ queryKey: ['home-appointments'] });
      void queryClient.invalidateQueries({ queryKey: ['slots'] });
    },
    onError: (e) => {
      if (isClientError(e)) idemKey.current = undefined;
      if (e instanceof ApiError && e.status === 412) {
        void queryClient.invalidateQueries({ queryKey: ['appointments'] });
      }
    },
    onSettled: () => {
      cancelSubmitting.current = false;
    },
  });

  function handleConfirmCancel(): void {
    if (cancelSubmitting.current || cancel.isPending || !cancelling) return;
    cancelSubmitting.current = true;
    cancel.mutate();
  }

  const now = dayjs();
  const all = appts.data ?? [];
  const upcoming = all.filter((a) => dayjs(a.start).isAfter(now) && a.status !== 'cancelled');
  const past = all.filter((a) => !upcoming.includes(a)).reverse();
  const rows = tab === 'upcoming' ? upcoming : past;

  const isCancelWithinTwoHours = !!cancelling && dayjs(cancelling.start).diff(now, 'minute') < 120;
  const cancelTooLateError = cancel.error instanceof ApiError && cancel.error.code === 'cancellation-too-late';

  return (
    <div className="shp-page">
      <PageHeader
        title={t('appt.title')}
        actions={
          <Button component={Link} to="/book">
            {t('nav.book')}
          </Button>
        }
      />
      <ProblemAlert error={appts.error ?? me.error} />
      <Tabs value={tab} onChange={setTab} mb="md">
        <Tabs.List>
          <Tabs.Tab value="upcoming">
            {t('appt.upcoming')} ({upcoming.length})
          </Tabs.Tab>
          <Tabs.Tab value="past">
            {t('appt.past')} ({past.length})
          </Tabs.Tab>
        </Tabs.List>
        <Tabs.Panel value={tab ?? 'upcoming'}>
          <Card flush>
            {appts.isLoading || me.isLoading ? (
              <Loading />
            ) : rows.length === 0 ? (
              <EmptyState title={t('appt.none')} />
            ) : (
              <table className="shp-tbl">
                <thead>
                  <tr>
                    <th>{t('appt.when')}</th>
                    <th>{t('appt.doctor')}</th>
                    <th>{t('appt.specialty')}</th>
                    <th>{t('appt.status')}</th>
                    <th />
                  </tr>
                </thead>
                <tbody>
                  {rows.map((a) => (
                    <tr key={a.id}>
                      <td className="strong">{formatVnDateTime(a.start)}</td>
                      <td>
                        {participantName(a, 'Practitioner')}
                        {a.description && <span className="sub">{a.description}</span>}
                      </td>
                      <td>{specialtyName(a.serviceType?.[0]?.coding?.[0]?.code)}</td>
                      <td>
                        <StatusChip status={a.status} />
                      </td>
                      <td className="tight">
                        <Group gap={4} wrap="nowrap" justify="flex-end">
                          <Button size="xs" variant="subtle" onClick={() => setViewingId(a.id)}>
                            {t('common.view')}
                          </Button>
                          {a.status === 'booked' && tab === 'upcoming' && (
                            <>
                              <Button size="xs" variant="subtle" onClick={() => setRescheduling(a)}>
                                {t('appt.reschedule')}
                              </Button>
                              <Button
                                size="xs"
                                variant="subtle"
                                color="red"
                                style={{ color: '#a61e1e' }}
                                onClick={() => {
                                  cancel.reset();
                                  idemKey.current = undefined;
                                  setReason('patient-request');
                                  setCancelling(a);
                                }}
                              >
                                {t('appt.cancel')}
                              </Button>
                            </>
                          )}
                        </Group>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            )}
          </Card>
        </Tabs.Panel>
      </Tabs>

      <Modal opened={!!viewingId} onClose={() => setViewingId(undefined)} title={t('appt.detailTitle')}>
        <ProblemAlert error={detail.error} />
        {detail.isLoading ? (
          <Loading />
        ) : (
          detail.data && (
            <Stack gap="sm">
              <dl className="shp-kv">
                <dt>{t('appt.when')}</dt>
                <dd className="strong">{formatVnDateTime(detail.data.start)}</dd>
                <dt>{t('appt.doctor')}</dt>
                <dd>{participantName(detail.data, 'Practitioner')}</dd>
                <dt>{t('appt.specialty')}</dt>
                <dd>{specialtyName(detail.data.serviceType?.[0]?.coding?.[0]?.code)}</dd>
                <dt>{t('appt.status')}</dt>
                <dd>
                  <StatusChip status={detail.data.status} />
                </dd>
                {detail.data.description && (
                  <>
                    <dt>{t('appt.reason')}</dt>
                    <dd>{detail.data.description}</dd>
                  </>
                )}
                {cancelReasonDisplay(detail.data) && (
                  <>
                    <dt>{t('appt.cancelledReason')}</dt>
                    <dd>{cancelReasonDisplay(detail.data)}</dd>
                  </>
                )}
                {detail.data.extension?.some((e) => e.url.endsWith('rescheduled-from')) && (
                  <>
                    <dt>{t('appt.rescheduledFrom')}</dt>
                    <dd>
                      {detail.data.extension
                        .find((e) => e.url.endsWith('rescheduled-from'))
                        ?.valueReference?.reference?.replace('Appointment/', '')}
                    </dd>
                  </>
                )}
              </dl>
              <Group justify="flex-end">
                <Button variant="default" onClick={() => setViewingId(undefined)}>
                  {t('common.close')}
                </Button>
              </Group>
            </Stack>
          )
        )}
      </Modal>

      {rescheduling && <RescheduleModal appointment={rescheduling} onClose={() => setRescheduling(undefined)} />}

      <Modal opened={!!cancelling} onClose={() => setCancelling(undefined)} title={t('appt.cancelTitle')}>
        {cancelling && (
          <>
            <Text fw={600}>{formatVnDateTime(cancelling.start)}</Text>
            <Text size="sm" c="dimmed" mb="md">
              {participantName(cancelling, 'Practitioner')}
            </Text>
            <Select
              label={t('appt.cancelReason')}
              data={PATIENT_REASONS.map((r) => ({ value: r.code, label: r.display }))}
              value={reason}
              onChange={(v) => {
                setReason(v);
                idemKey.current = undefined;
                cancel.reset();
              }}
              mb="sm"
            />
            {isCancelWithinTwoHours ? (
              <Alert color="orange" title={t('appt.cancelTooLateWarnTitle')} mb="md">
                {t('appt.cancelTooLateWarn')}
              </Alert>
            ) : (
              <Alert color="gray" variant="light" mb="md">
                {t('appt.cancelHint')}
              </Alert>
            )}
            <ProblemAlert error={cancel.error} />
            {cancelTooLateError && (
              <Alert color="orange" mb="md">
                {t('appt.cancelTooLateDetail')}
              </Alert>
            )}
            <Group justify="flex-end">
              <Button variant="default" onClick={() => setCancelling(undefined)} disabled={cancel.isPending}>
                {t('common.close')}
              </Button>
              <Button
                color="red.9"
                loading={cancel.isPending}
                disabled={cancel.isPending}
                onClick={handleConfirmCancel}
              >
                {t('appt.cancel')}
              </Button>
            </Group>
          </>
        )}
      </Modal>
    </div>
  );
}
