import { Alert, Button, Group, Modal, Select, Stack, Tabs, Text } from '@mantine/core';
import type { Appointment } from '@medplum/fhirtypes';
import { notifications } from '@mantine/notifications';
import { IconUsers } from '@tabler/icons-react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import dayjs from 'dayjs';
import { useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useSearchParams } from 'react-router-dom';
import { getMe, listMyProfiles, type ManagedProfile } from '@/api/clinical';
import { ApiError, isClientError, newIdempotencyKey } from '@/api/client';
import {
  appointmentComment,
  appointmentSpecialty,
  cancelAppointment,
  getAppointment,
  participantName,
  participantRef,
  searchAppointments,
} from '@/api/scheduling';
import { refId } from '@/api/fhir';
import { CANCEL_REASONS, specialtyName } from '@/api/terminology';
import { vnDateTime } from '@/api/vnTime';
import { Card, EmptyState, Loading, PageHeader, ProblemAlert, StatusChip } from '@/components/ui';
import { usePractitionerDirectory } from '@/hooks/useDirectoryNames';
import { useDisplayUserName } from '@/hooks/useDisplayUserName';
import { isRefreshedAfterConflict, useConflictReload } from './appointmentConflict';
import { ConflictReloadAlert } from './ConflictReloadAlert';
import { RescheduleModal } from './RescheduleModal';

// Reasons a patient may pick when self-cancelling (other reasons are for the system/staff use).
const PATIENT_REASONS = CANCEL_REASONS.filter((r) => ['patient-request', 'other'].includes(r.code));

function cancelReasonDisplay(appt: Appointment): string | undefined {
  const code = appt.cancelationReason?.coding?.[0]?.code;
  if (!code) return undefined;
  return CANCEL_REASONS.find((r) => r.code === code)?.display ?? code;
}

export function MyAppointmentsPage() {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [searchParams, setSearchParams] = useSearchParams();
  const practitionerDirectory = usePractitionerDirectory();
  const displayUserName = useDisplayUserName();
  const [tab, setTab] = useState<string | null>('upcoming');
  const [viewingId, setViewingId] = useState<string | undefined>();
  const [rescheduling, setRescheduling] = useState<Appointment | undefined>();
  const [cancelling, setCancelling] = useState<Appointment | undefined>();
  const [reason, setReason] = useState<string | null>('patient-request');
  const idemKey = useRef<string | undefined>(undefined);
  const cancelSubmitting = useRef(false);
  // One guard at page scope for both actions: it survives closing a dialog and switching between cancel and reschedule.
  const conflict = useConflictReload();
  const cancelTarget = cancelling && conflict.current(cancelling);

  const me = useQuery({ queryKey: ['me'], queryFn: getMe });
  const hasLinkedProfiles = (me.data?.linkedProfiles?.length ?? 0) > 0;
  const profilesQuery = useQuery({
    queryKey: ['my-profiles'],
    queryFn: listMyProfiles,
    enabled: hasLinkedProfiles,
  });

  const familyPatientRefs = useMemo(() => {
    const own = me.data?.fhirUser;
    if (!own) return [];
    const linked = (me.data?.linkedProfiles ?? []).map((l) =>
      l.patientId.startsWith('Patient/') ? l.patientId : `Patient/${l.patientId}`,
    );
    return Array.from(new Set([own, ...linked]));
  }, [me.data?.fhirUser, me.data?.linkedProfiles]);

  const rawProfileParam = searchParams.get('patient');
  const activeProfileFilter = useMemo(() => {
    const own = me.data?.fhirUser;
    if (!rawProfileParam || !own) return own ?? 'self';
    if (rawProfileParam === 'all') return 'all';
    const normalized = rawProfileParam.startsWith('Patient/') ? rawProfileParam : `Patient/${rawProfileParam}`;
    return familyPatientRefs.includes(normalized) ? normalized : own;
  }, [rawProfileParam, me.data?.fhirUser, familyPatientRefs]);

  const setProfileFilter = (next: string) => {
    const params = new URLSearchParams(searchParams);
    if (!me.data?.fhirUser || next === me.data.fhirUser) {
      params.delete('patient');
    } else {
      params.set('patient', next);
    }
    setSearchParams(params, { replace: true });
  };

  const appts = useQuery({
    queryKey: ['appointments', 'family', familyPatientRefs],
    queryFn: async () => {
      const lists = await Promise.all(familyPatientRefs.map((ref) => searchAppointments({ patient: ref })));
      const byId = new Map<string, Appointment>();
      for (const arr of lists) {
        for (const item of arr) {
          if (item.id) byId.set(item.id, item);
        }
      }
      return Array.from(byId.values()).sort((a, b) => dayjs(a.start).valueOf() - dayjs(b.start).valueOf());
    },
    enabled: familyPatientRefs.length > 0,
  });

  const profileLabels = useMemo(() => {
    const map = new Map<string, { readonly name: string; readonly relLabel: string; readonly isSelf: boolean }>();
    const ownRef = me.data?.fhirUser;
    const resolvedSelfName =
      me.data?.name?.trim() ||
      (displayUserName && displayUserName !== 'Tài khoản mới' ? displayUserName : undefined) ||
      t('relatives.rel.self');
    if (ownRef) {
      map.set(ownRef, {
        name: resolvedSelfName,
        relLabel: t('relatives.rel.self'),
        isSelf: true,
      });
    }
    for (const p of (profilesQuery.data ?? []) as readonly ManagedProfile[]) {
      const ref = p.patientId.startsWith('Patient/') ? p.patientId : `Patient/${p.patientId}`;
      map.set(ref, {
        name: p.displayName?.trim() || (p.relationship === 'self' ? resolvedSelfName : p.patientId),
        relLabel: t(`relatives.rel.${p.relationship}`, { defaultValue: p.relationship }),
        isSelf: p.relationship === 'self',
      });
    }
    for (const l of me.data?.linkedProfiles ?? []) {
      const ref = l.patientId.startsWith('Patient/') ? l.patientId : `Patient/${l.patientId}`;
      if (!map.has(ref)) {
        map.set(ref, {
          name: l.patientId,
          relLabel: t(`relatives.rel.${l.relationship}`, { defaultValue: l.relationship }),
          isSelf: false,
        });
      }
    }
    return map;
  }, [me.data?.fhirUser, me.data?.name, me.data?.linkedProfiles, profilesQuery.data, displayUserName, t]);

  const detail = useQuery({
    queryKey: ['appointment', viewingId],
    queryFn: () => getAppointment(viewingId!),
    enabled: !!viewingId,
  });

  const cancel = useMutation({
    mutationFn: (target: Appointment) => {
      idemKey.current ??= newIdempotencyKey();
      return cancelAppointment(target, reason ?? 'patient-request', idemKey.current);
    },
    onSuccess: (_cancelled, target) => {
      notifications.show({ color: 'teal', message: t('appt.cancelled') });
      // Drop the cached S12 copy, so the detail dialog never shows the state from before the cancellation.
      void queryClient.resetQueries({ queryKey: ['appointment', target.id], exact: true });
      setCancelling(undefined);
      idemKey.current = undefined;
      void queryClient.invalidateQueries({ queryKey: ['appointments'] });
      void queryClient.invalidateQueries({ queryKey: ['home-appointments'] });
      void queryClient.invalidateQueries({ queryKey: ['slots'] });
    },
    onError: async (e, target) => {
      if (isClientError(e)) idemKey.current = undefined;
      await conflict.onError(e, target);
    },
    onSettled: () => {
      cancelSubmitting.current = false;
    },
  });

  function handleConfirmCancel(): void {
    if (cancelSubmitting.current || cancel.isPending || !cancelTarget || conflict.isStale(cancelTarget)) return;
    cancelSubmitting.current = true;
    cancel.mutate(cancelTarget);
  }

  const now = dayjs();
  const allFamily = (appts.data ?? []).map(conflict.current);
  const upcomingCountsByRef = useMemo(() => {
    const counts = new Map<string, number>();
    for (const a of allFamily) {
      if (dayjs(a.start).isAfter(now) && a.status !== 'cancelled') {
        const pRef = participantRef(a, 'Patient');
        if (pRef) counts.set(pRef, (counts.get(pRef) ?? 0) + 1);
      }
    }
    return counts;
  }, [allFamily, now]);

  const linkedUpcomingBookedCount = useMemo(
    () =>
      allFamily.filter((a) => {
        const pRef = participantRef(a, 'Patient');
        return pRef && pRef !== me.data?.fhirUser && a.status === 'booked' && dayjs(a.start).isAfter(now);
      }).length,
    [allFamily, me.data?.fhirUser, now],
  );

  const all = useMemo(
    () =>
      activeProfileFilter === 'all'
        ? allFamily
        : allFamily.filter((a) => participantRef(a, 'Patient') === activeProfileFilter),
    [allFamily, activeProfileFilter],
  );
  const upcoming = all.filter((a) => dayjs(a.start).isAfter(now) && a.status !== 'cancelled');
  const past = all.filter((a) => !upcoming.includes(a)).reverse();
  const rows = tab === 'upcoming' ? upcoming : past;
  const showPatientColumn = hasLinkedProfiles && activeProfileFilter !== me.data?.fhirUser;

  function renderDoctorName(appt: Appointment) {
    const inline = participantName(appt, 'Practitioner');
    if (inline) return inline;
    const id = refId(participantRef(appt, 'Practitioner'));
    const resolved = id ? practitionerDirectory.names.get(id) : undefined;
    if (resolved) return resolved;
    if (practitionerDirectory.isLoading) {
      return (
        <Text span size="sm" c="dimmed" aria-busy="true">
          {t('appt.loadingDoctor')}
        </Text>
      );
    }
    return (
      <Text span size="sm" c="dimmed">
        {t('appt.unknownDoctor')}
      </Text>
    );
  }

  function renderPatientBadge(appt: Appointment) {
    const pRef = participantRef(appt, 'Patient');
    const info = pRef ? profileLabels.get(pRef) : undefined;
    const actorDisplay = appt.participant?.find((p) => p.actor?.reference?.startsWith('Patient/'))?.actor?.display;
    const label = info?.name ?? actorDisplay ?? '—';
    return (
      <div>
        <span className="strong">{label}</span>
        {info && <span className="sub">{info.relLabel}</span>}
      </div>
    );
  }

  const isCancelWithinTwoHours = !!cancelTarget && dayjs(cancelTarget.start).diff(now, 'minute') < 120;
  const cancelTooLateError = cancel.error instanceof ApiError && cancel.error.code === 'cancellation-too-late';

  return (
    <div className="shp-page">
      <PageHeader
        title={t('appt.title')}
        actions={
          <Button
            component={Link}
            to={
              activeProfileFilter !== 'all' && activeProfileFilter !== me.data?.fhirUser
                ? `/book?patient=${encodeURIComponent(activeProfileFilter)}`
                : '/book'
            }
          >
            {t('nav.book')}
          </Button>
        }
      />
      <ProblemAlert error={appts.error ?? me.error} />
      {hasLinkedProfiles && familyPatientRefs.length > 1 && (
        <div style={{ marginBottom: 12 }}>
          <Card>
            <Group justify="space-between" align="center" wrap="wrap" gap="xs">
              <Group gap={6} align="center">
                <IconUsers size={16} aria-hidden />
                <Text size="sm" fw={600}>
                  {t('appt.profileFilter')}
                </Text>
              </Group>
              <Group gap={6} wrap="wrap">
                {familyPatientRefs.map((ref) => {
                  const info = profileLabels.get(ref);
                  const count = upcomingCountsByRef.get(ref) ?? 0;
                  const active = activeProfileFilter === ref;
                  return (
                    <Button
                      key={ref}
                      size="xs"
                      variant={active ? 'filled' : 'default'}
                      onClick={() => setProfileFilter(ref)}
                    >
                      {info?.isSelf
                        ? t('common.selfProfile', { name: info.name })
                        : `${info?.name ?? ref} · ${info?.relLabel ?? ''}`}
                      {count > 0 ? ` (${count})` : ''}
                    </Button>
                  );
                })}
                <Button
                  size="xs"
                  variant={activeProfileFilter === 'all' ? 'filled' : 'default'}
                  onClick={() => setProfileFilter('all')}
                >
                  {t('appt.allFamily')}
                </Button>
              </Group>
            </Group>
          </Card>
        </div>
      )}
      {hasLinkedProfiles && activeProfileFilter === me.data?.fhirUser && linkedUpcomingBookedCount > 0 && (
        <div style={{ marginBottom: 12 }}>
          <Card>
            <Group justify="space-between" align="center" wrap="wrap" gap="xs">
              <Group gap={8} align="center">
                <IconUsers size={18} aria-hidden />
                <div>
                  <Text size="sm" fw={700}>
                    {t('appt.bookedForFamilyTitle')}
                  </Text>
                  <Text size="sm">
                    {t('appt.bookedForFamilyPre')} <strong>{linkedUpcomingBookedCount}</strong>{' '}
                    {t('appt.bookedForFamilyPost')}
                  </Text>
                </div>
              </Group>
              <Button size="xs" variant="default" onClick={() => setProfileFilter('all')}>
                {t('appt.viewAllFamily')}
              </Button>
            </Group>
          </Card>
        </div>
      )}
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
                    {showPatientColumn && <th>{t('appt.examinee')}</th>}
                    <th>{t('appt.doctor')}</th>
                    <th>{t('appt.specialty')}</th>
                    <th>{t('appt.status')}</th>
                    <th />
                  </tr>
                </thead>
                <tbody>
                  {rows.map((a) => (
                    <tr key={a.id}>
                      <td className="strong">{vnDateTime(a.start)}</td>
                      {showPatientColumn && <td>{renderPatientBadge(a)}</td>}
                      <td>
                        {renderDoctorName(a)}
                        {appointmentComment(a) && <span className="sub">{appointmentComment(a)}</span>}
                      </td>
                      <td>{specialtyName(appointmentSpecialty(a))}</td>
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
                <dd className="strong">{vnDateTime(detail.data.start)}</dd>
                {hasLinkedProfiles && (
                  <>
                    <dt>{t('appt.examinee')}</dt>
                    <dd>
                      {(() => {
                        const pRef = participantRef(detail.data, 'Patient');
                        const info = pRef ? profileLabels.get(pRef) : undefined;
                        return info ? `${info.name} (${info.relLabel})` : '—';
                      })()}
                    </dd>
                  </>
                )}
                <dt>{t('appt.doctor')}</dt>
                <dd>{renderDoctorName(detail.data)}</dd>
                <dt>{t('appt.specialty')}</dt>
                <dd>{specialtyName(appointmentSpecialty(detail.data))}</dd>
                <dt>{t('appt.status')}</dt>
                <dd>
                  <StatusChip status={detail.data.status} />
                </dd>
                {appointmentComment(detail.data) && (
                  <>
                    <dt>{t('appt.reason')}</dt>
                    <dd>{appointmentComment(detail.data)}</dd>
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
                      {(() => {
                        const prevId = detail.data.extension
                          .find((e) => e.url.endsWith('rescheduled-from'))
                          ?.valueReference?.reference?.replace('Appointment/', '');
                        const prev = prevId ? (appts.data ?? []).find((x) => x.id === prevId) : undefined;
                        if (prev) {
                          return (
                            <>
                              {vnDateTime(prev.start)} · {renderDoctorName(prev)}
                            </>
                          );
                        }
                        return prevId ? t('appt.previousAppointment', { id: prevId.slice(-6) }) : '—';
                      })()}
                    </dd>
                  </>
                )}
              </dl>
              <Group justify="space-between">
                <div>
                  {detail.data.status === 'fulfilled' && (
                    <Button
                      component={Link}
                      to="/documents"
                      size="xs"
                      variant="light"
                      onClick={() => setViewingId(undefined)}
                    >
                      {t('nav.myDocuments')}
                    </Button>
                  )}
                </div>
                <Button variant="default" onClick={() => setViewingId(undefined)}>
                  {t('common.close')}
                </Button>
              </Group>
            </Stack>
          )
        )}
      </Modal>

      {rescheduling && (
        <RescheduleModal
          appointment={conflict.current(rescheduling)}
          conflict={conflict}
          onClose={() => setRescheduling(undefined)}
        />
      )}

      <Modal opened={!!cancelling} onClose={() => setCancelling(undefined)} title={t('appt.cancelTitle')}>
        {cancelTarget && (
          <>
            <Text fw={600}>{vnDateTime(cancelTarget.start)}</Text>
            <Text size="sm" c="dimmed" mb="md">
              {renderDoctorName(cancelTarget)}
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
            {conflict.isStale(cancelTarget) && (!cancel.isPending || conflict.isReloading(cancelTarget)) && (
              <ConflictReloadAlert
                loading={conflict.isReloading(cancelTarget)}
                onRetry={() => void conflict.reload(cancelTarget)}
              />
            )}
            {cancelTarget.status !== 'booked' ? (
              <Alert color="orange" mb="md">
                {t('appt.noLongerChangeable')}
              </Alert>
            ) : (
              isRefreshedAfterConflict(cancel.error, cancel.variables, cancelTarget) && (
                <Alert color="orange" mb="md">
                  {t('appt.confirmAgain')}
                </Alert>
              )
            )}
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
                disabled={cancel.isPending || conflict.isStale(cancelTarget) || cancelTarget.status !== 'booked'}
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
