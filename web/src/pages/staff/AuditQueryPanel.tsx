import { Badge, Button, Group, Modal, MultiSelect, Stack, Text, TextInput } from '@mantine/core';
import { useInfiniteQuery } from '@tanstack/react-query';
import { useState, type FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import {
  AUDIT_ACTIONS,
  AUDIT_OUTCOMES,
  AUDIT_PURPOSES,
  searchAuditEvents,
  type AuditAction,
  type AuditOutcome,
  type AuditPurpose,
  type AuditQuery,
} from '@/api/audit';

type AuditRow = Awaited<ReturnType<typeof searchAuditEvents>>['items'][number];
import { useAuth } from '@/auth/useAuth';
import { Card, EmptyState, Loading, ProblemAlert } from '@/components/ui';
import { AUDIT_QUERY_MAX_DAYS, auditPermissions, auditRangeProblem, validAuditPatientId } from './auditValidation';

function vietnamDateTime(value: string): string {
  return new Intl.DateTimeFormat('sv-SE', {
    timeZone: 'Asia/Ho_Chi_Minh',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    hourCycle: 'h23',
  })
    .format(new Date(value))
    .replace(' ', 'T');
}

function toInstant(value: string): string {
  if (!value) return '';
  const date = new Date(`${value}:00+07:00`);
  return Number.isFinite(date.getTime()) ? date.toISOString() : '';
}

function toEndInstant(value: string, fromInstant?: string, maxDays?: number): string {
  if (!value) return '';
  const date = new Date(`${value}:59.999+07:00`);
  if (!Number.isFinite(date.getTime())) return '';
  if (fromInstant && maxDays) {
    const startMs = Date.parse(fromInstant);
    const maxEndMs = startMs + maxDays * 86_400_000;
    if (Number.isFinite(startMs) && date.getTime() > maxEndMs && date.getTime() - 59_999 <= maxEndMs) {
      return new Date(maxEndMs).toISOString();
    }
  }
  return date.toISOString();
}

function defaultRange() {
  const now = Date.now();

  return {
    from: vietnamDateTime(new Date(now - 7 * 86_400_000).toISOString()),
    to: vietnamDateTime(new Date(now).toISOString()),
  };
}

/** A1: audit search with role-aware filters and cursor pagination. */
export function AuditQueryPanel() {
  const { t } = useTranslation();
  const { user } = useAuth();
  const permissions = auditPermissions(user?.roles ?? []);

  const [range, setRange] = useState(defaultRange);
  const [patientId, setPatientId] = useState('');
  const [actor, setActor] = useState('');
  const [actions, setActions] = useState<AuditAction[]>([]);
  const [outcomes, setOutcomes] = useState<AuditOutcome[]>([]);
  const [purposes, setPurposes] = useState<AuditPurpose[]>([]);
  const [submitted, setSubmitted] = useState<AuditQuery>();
  const [attempted, setAttempted] = useState(false);
  const [searchVersion, setSearchVersion] = useState(0);
  const [selectedRecord, setSelectedRecord] = useState<AuditRow>();

  const from = toInstant(range.from);
  const to = toEndInstant(range.to, from, AUDIT_QUERY_MAX_DAYS);

  const rangeProblem = auditRangeProblem(from, to, AUDIT_QUERY_MAX_DAYS);

  const patientProblem = permissions.canFilterPatient && !validAuditPatientId(patientId);

  const actorProblem = actor.trim().length > 256;

  const valid = !rangeProblem && !patientProblem && !actorProblem;

  const events = useInfiniteQuery({
    queryKey: [
      'audit',
      'events',
      user?.sub,
      permissions.canSeeReason,
      permissions.canFilterPatient,
      submitted,
      searchVersion,
    ],
    enabled: permissions.canAccess && !!submitted && (permissions.canFilterPatient || !submitted.patientId),
    initialPageParam: undefined as string | undefined,
    queryFn: ({ pageParam, signal }) =>
      searchAuditEvents(
        {
          ...submitted!,
          cursor: pageParam,
        },
        signal,
      ),
    getNextPageParam: (page) => page.nextCursor ?? undefined,
    retry: false,
    staleTime: 0,
    gcTime: 0,
    refetchOnWindowFocus: false,
  });

  const submit = (event: FormEvent) => {
    event.preventDefault();
    setAttempted(true);

    if (!valid || !permissions.canAccess) return;

    setSubmitted({
      from,
      to,
      patientId: permissions.canFilterPatient && patientId.trim() ? patientId.trim() : undefined,
      actor: actor.trim() || undefined,
      action: actions.length ? actions : undefined,
      outcome: outcomes.length ? outcomes : undefined,
      purposeOfUse: purposes.length ? purposes : undefined,
      limit: 50,
    });

    setSearchVersion((current) => current + 1);
  };

  const reset = () => {
    setRange(defaultRange());
    setPatientId('');
    setActor('');
    setActions([]);
    setOutcomes([]);
    setPurposes([]);
    setSubmitted(undefined);
    setAttempted(false);
  };

  const records = events.data?.pages.flatMap((page) => page.items) ?? [];

  if (!permissions.canAccess) return null;

  return (
    <Stack gap="md">
      <Card title={t('audit.filters')}>
        <form onSubmit={submit} noValidate>
          <Stack gap="sm">
            <Group grow align="flex-start">
              <TextInput
                type="datetime-local"
                label={t('audit.from')}
                value={range.from}
                required
                onChange={(event) =>
                  setRange({
                    ...range,
                    from: event.currentTarget.value,
                  })
                }
              />

              <TextInput
                type="datetime-local"
                label={t('audit.to')}
                value={range.to}
                required
                onChange={(event) =>
                  setRange({
                    ...range,
                    to: event.currentTarget.value,
                  })
                }
              />
            </Group>

            <Text size="xs" c="dimmed">
              {t('audit.queryRangeHint')}
            </Text>

            {attempted && rangeProblem && (
              <Text size="sm" c="red" role="alert">
                {t(`audit.range.${rangeProblem}`, {
                  max: AUDIT_QUERY_MAX_DAYS,
                })}
              </Text>
            )}

            <Group grow align="flex-start">
              {permissions.canFilterPatient && (
                <TextInput
                  label={t('audit.patientId')}
                  value={patientId}
                  error={attempted && patientProblem ? t('audit.invalidPatientId') : undefined}
                  onChange={(event) => setPatientId(event.currentTarget.value)}
                />
              )}

              <TextInput
                label={t('audit.actor')}
                value={actor}
                maxLength={256}
                onChange={(event) => setActor(event.currentTarget.value)}
              />
            </Group>

            <Group grow align="flex-start">
              <MultiSelect
                label={t('audit.action')}
                data={AUDIT_ACTIONS.map((value) => ({
                  value,
                  label: t(`audit.actions.${value}`),
                }))}
                value={actions}
                onChange={(value) => setActions(value as AuditAction[])}
                clearable
              />

              <MultiSelect
                label={t('audit.outcome')}
                data={AUDIT_OUTCOMES.map((value) => ({
                  value,
                  label: t(`audit.outcomes.${value}`),
                }))}
                value={outcomes}
                onChange={(value) => setOutcomes(value as AuditOutcome[])}
                clearable
              />

              <MultiSelect
                label={t('audit.purposeOfUse')}
                data={AUDIT_PURPOSES.map((value) => ({
                  value,
                  label: t(`audit.purposes.${value}`),
                }))}
                value={purposes}
                onChange={(value) => setPurposes(value as AuditPurpose[])}
                clearable
              />
            </Group>

            <Group justify="flex-end">
              <Button variant="default" onClick={reset}>
                {t('audit.reset')}
              </Button>

              <Button type="submit" loading={events.isFetching}>
                {t('audit.search')}
              </Button>
            </Group>
          </Stack>
        </form>
      </Card>

      <Card title={t('audit.results')} count={records.length}>
        <ProblemAlert error={events.error} />

        {!submitted ? (
          <EmptyState title={t('audit.searchHint')} />
        ) : events.isLoading ? (
          <Loading />
        ) : records.length === 0 ? (
          events.isError ? null : (
            <EmptyState title={t('common.noData')} />
          )
        ) : (
          <>
            <div style={{ overflowX: 'auto' }}>
              <table className="shp-tbl">
                <thead>
                  <tr>
                    <th>{t('audit.occurredAt')}</th>
                    <th>{t('audit.actor')}</th>
                    <th>{t('audit.service')}</th>
                    <th>{t('audit.action')}</th>
                    <th>{t('audit.resource')}</th>
                    <th>{t('audit.outcome')}</th>
                    <th>{t('audit.purposeOfUse')}</th>

                    {permissions.canSeeReason && <th>{t('audit.reason')}</th>}
                  </tr>
                </thead>

                <tbody>
                  {records.map((record) => (
                    <tr key={record.eventId} onClick={() => setSelectedRecord(record)} style={{ cursor: 'pointer' }}>
                      <td>{vietnamDateTime(record.occurredAt).replace('T', ' ')}</td>

                      <td>
                        <div className="strong">{record.actor.subject}</div>

                        <Text size="xs" c="dimmed">
                          {t(`role.${record.actor.role}`, {
                            defaultValue: record.actor.role,
                          })}
                        </Text>

                        {record.actor.fhirUser && (
                          <Text size="xs" c="dimmed">
                            {record.actor.fhirUser}
                          </Text>
                        )}
                      </td>

                      <td>{record.service}</td>

                      <td>
                        {t(`audit.actions.${record.action}`, {
                          defaultValue: record.action,
                        })}
                      </td>

                      <td>{record.resource}</td>

                      <td>
                        <Text size="sm" c={record.outcome === 'success' ? 'teal' : 'red'}>
                          {t(`audit.outcomes.${record.outcome}`, {
                            defaultValue: record.outcome,
                          })}
                        </Text>
                      </td>

                      <td>
                        {record.purposeOfUse
                          ? t(`audit.purposes.${record.purposeOfUse}`, {
                              defaultValue: record.purposeOfUse,
                            })
                          : '-'}
                      </td>

                      {permissions.canSeeReason && <td>{record.reason ?? '-'}</td>}
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>

            {events.hasNextPage && (
              <Group justify="center" mt="md">
                <Button
                  variant="default"
                  loading={events.isFetchingNextPage}
                  onClick={() => void events.fetchNextPage()}
                >
                  {t('audit.loadMore')}
                </Button>
              </Group>
            )}
          </>
        )}
      </Card>

      <Modal
        opened={Boolean(selectedRecord)}
        onClose={() => setSelectedRecord(undefined)}
        title="Chi tiết sự kiện kiểm toán"
        size="lg"
      >
        {selectedRecord && (
          <Stack gap="xs">
            <Group justify="space-between">
              <Text size="xs" c="dimmed">
                Thời gian (VN)
              </Text>
              <Text size="sm" fw={500}>
                {vietnamDateTime(selectedRecord.occurredAt).replace('T', ' ')}
              </Text>
            </Group>
            <Group justify="space-between">
              <Text size="xs" c="dimmed">
                Mã sự kiện
              </Text>
              <Text size="xs" ff="monospace">
                {selectedRecord.eventId}
              </Text>
            </Group>
            <Group justify="space-between">
              <Text size="xs" c="dimmed">
                Người thực hiện
              </Text>
              <Text size="sm">
                {selectedRecord.actor.subject} (
                {t(`role.${selectedRecord.actor.role}`, { defaultValue: selectedRecord.actor.role })})
              </Text>
            </Group>
            {selectedRecord.actor.fhirUser && (
              <Group justify="space-between">
                <Text size="xs" c="dimmed">
                  FHIR User
                </Text>
                <Text size="sm">{selectedRecord.actor.fhirUser}</Text>
              </Group>
            )}
            <Group justify="space-between">
              <Text size="xs" c="dimmed">
                Dịch vụ / Hành động
              </Text>
              <Text size="sm">
                {selectedRecord.service} ·{' '}
                {t(`audit.actions.${selectedRecord.action}`, { defaultValue: selectedRecord.action })}
              </Text>
            </Group>
            <Group justify="space-between">
              <Text size="xs" c="dimmed">
                Tài nguyên
              </Text>
              <Text size="sm" ff="monospace">
                {selectedRecord.resource}
              </Text>
            </Group>
            <Group justify="space-between">
              <Text size="xs" c="dimmed">
                Kết quả / Mục đích
              </Text>
              <Group gap="xs">
                <Badge color={selectedRecord.outcome === 'success' ? 'teal' : 'red'}>
                  {t(`audit.outcomes.${selectedRecord.outcome}`, { defaultValue: selectedRecord.outcome })}
                </Badge>
                {selectedRecord.purposeOfUse && (
                  <Badge variant="light">
                    {t(`audit.purposes.${selectedRecord.purposeOfUse}`, {
                      defaultValue: selectedRecord.purposeOfUse,
                    })}
                  </Badge>
                )}
              </Group>
            </Group>
            {permissions.canSeeReason && selectedRecord.reason && (
              <div>
                <Text size="xs" c="dimmed" mb={2}>
                  Lý do truy cập (Break-Glass / Ghi chú)
                </Text>
                <Text size="sm">{selectedRecord.reason}</Text>
              </div>
            )}
          </Stack>
        )}
      </Modal>
    </Stack>
  );
}
