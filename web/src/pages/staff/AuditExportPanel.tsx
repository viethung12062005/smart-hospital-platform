import { Button, Group, Stack, Text, Textarea, TextInput } from '@mantine/core';
import { useMutation, useQuery } from '@tanstack/react-query';
import { useState, type FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { createAuditExport, downloadAuditExport, getAuditExport } from '@/api/audit';
import { useAuth } from '@/auth/useAuth';
import { Card, EmptyState, Loading, ProblemAlert } from '@/components/ui';
import {
  AUDIT_EXPORT_MAX_DAYS,
  AUDIT_EXPORT_PURPOSE_MAX_LENGTH,
  auditPermissions,
  auditRangeProblem,
  validAuditPatientId,
  validExportPurpose,
} from './auditValidation';

function vietnamDateTime(value: Date): string {
  return new Intl.DateTimeFormat('sv-SE', {
    timeZone: 'Asia/Ho_Chi_Minh',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    hourCycle: 'h23',
  })
    .format(value)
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
    from: vietnamDateTime(new Date(now - 30 * 86_400_000)),
    to: vietnamDateTime(new Date(now)),
  };
}

/** A3: observe one export and download its CSV on demand. */
function ExportJob({ exportId }: { readonly exportId: string }) {
  const { t } = useTranslation();
  const { user } = useAuth();

  const status = useQuery({
    queryKey: ['audit', 'export', user?.sub, user?.roles, exportId],
    queryFn: ({ signal }) => getAuditExport(exportId, signal),
    refetchInterval: (query) => {
      if (query.state.error) return false;

      const state = query.state.data?.status;

      return state === 'PENDING' || state === 'RUNNING' ? 3000 : false;
    },
    retry: false,
    gcTime: 0,
    refetchOnWindowFocus: false,
  });

  const download = useMutation({
    mutationFn: async () => {
      const blob = await downloadAuditExport(exportId);
      const url = URL.createObjectURL(blob);
      const link = document.createElement('a');
      link.href = url;
      link.download = 'audit-export.csv';

      document.body.appendChild(link);
      try {
        link.click();
      } finally {
        link.remove();
        window.setTimeout(() => URL.revokeObjectURL(url), 0);
      }
    },
    retry: false,
  });

  const job = status.data;

  return (
    <Card>
      <Stack gap="xs">
        <Text size="xs" c="dimmed">
          {t('audit.exportId')}: {exportId}
        </Text>

        <ProblemAlert error={status.error} />
        <ProblemAlert error={download.error} />

        {status.isLoading ? (
          <Loading />
        ) : status.isError || !job ? null : (
          <>
            <Group justify="space-between">
              <Text fw={500}>{t(`audit.exportStatuses.${job.status}`)}</Text>

              {job.rowCount != null && (
                <Text size="sm">
                  {t('audit.rowCount', {
                    count: job.rowCount,
                  })}
                </Text>
              )}
            </Group>

            {job.status === 'FAILED' && job.errorCode && (
              <Text size="sm" c="red" role="alert">
                {job.errorCode}
              </Text>
            )}
          </>
        )}

        {(status.isError || job) && (
          <Group justify="flex-end">
            <Button variant="default" loading={status.isFetching} onClick={() => void status.refetch()}>
              {t('audit.refresh')}
            </Button>

            {!status.isError && job?.status === 'COMPLETED' && (
              <Button loading={download.isPending} onClick={() => download.mutate()}>
                {t('audit.downloadCsv')}
              </Button>
            )}
          </Group>
        )}
      </Stack>
    </Card>
  );
}

/** A2/A3: request and monitor asynchronous CSV audit exports. */
export function AuditExportPanel() {
  const { t } = useTranslation();
  const { user } = useAuth();

  const permissions = auditPermissions(user?.roles ?? []);

  const [range, setRange] = useState(defaultRange);
  const [patientId, setPatientId] = useState('');
  const [purpose, setPurpose] = useState('');
  const [attempted, setAttempted] = useState(false);
  const [exportIds, setExportIds] = useState<string[]>([]);

  const from = toInstant(range.from);
  const to = toEndInstant(range.to, from, AUDIT_EXPORT_MAX_DAYS);

  const rangeProblem = auditRangeProblem(from, to, AUDIT_EXPORT_MAX_DAYS);

  const patientProblem = permissions.canFilterPatient && !validAuditPatientId(patientId);

  const purposeProblem = !validExportPurpose(purpose);

  const valid = !rangeProblem && !patientProblem && !purposeProblem;

  const create = useMutation({
    mutationFn: createAuditExport,
    onSuccess: (result) => {
      setExportIds((current) => [result.exportId, ...current.filter((id) => id !== result.exportId)]);

      setPurpose('');
      setAttempted(false);
    },
    retry: false,
  });

  const submit = (event: FormEvent) => {
    event.preventDefault();
    setAttempted(true);

    if (!valid || !permissions.canExport || create.isPending) {
      return;
    }

    create.mutate({
      from,
      to,
      format: 'csv',
      purpose: purpose.trim(),
      ...(permissions.canFilterPatient && patientId.trim() ? { patientId: patientId.trim() } : {}),
    });
  };

  if (!permissions.canExport) return null;

  return (
    <Stack gap="md">
      <Card title={t('audit.createExport')}>
        <form onSubmit={submit} noValidate>
          <Stack gap="sm">
            <ProblemAlert error={create.error} />

            <Group grow align="flex-start">
              <TextInput
                type="datetime-local"
                label={t('audit.from')}
                required
                value={range.from}
                disabled={create.isPending}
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
                required
                value={range.to}
                disabled={create.isPending}
                onChange={(event) =>
                  setRange({
                    ...range,
                    to: event.currentTarget.value,
                  })
                }
              />
            </Group>

            <Text size="xs" c="dimmed">
              {t('audit.exportRangeHint')}
            </Text>

            {attempted && rangeProblem && (
              <Text size="sm" c="red" role="alert">
                {t(`audit.range.${rangeProblem}`, {
                  max: AUDIT_EXPORT_MAX_DAYS,
                })}
              </Text>
            )}

            {permissions.canFilterPatient && (
              <TextInput
                label={t('audit.patientId')}
                value={patientId}
                disabled={create.isPending}
                error={attempted && patientProblem ? t('audit.invalidPatientId') : undefined}
                onChange={(event) => setPatientId(event.currentTarget.value)}
              />
            )}

            <Textarea
              label={t('audit.exportPurpose')}
              description={t('audit.exportPurposeHint')}
              required
              minRows={3}
              maxLength={AUDIT_EXPORT_PURPOSE_MAX_LENGTH}
              value={purpose}
              disabled={create.isPending}
              error={attempted && purposeProblem ? t('audit.invalidPurpose') : undefined}
              onChange={(event) => setPurpose(event.currentTarget.value)}
            />

            <Text size="xs" c="dimmed">
              {purpose.length}/{AUDIT_EXPORT_PURPOSE_MAX_LENGTH}
            </Text>

            <Group justify="flex-end">
              <Button type="submit" loading={create.isPending}>
                {t('audit.requestExport')}
              </Button>
            </Group>
          </Stack>
        </form>
      </Card>

      <Card title={t('audit.exportJobs')} count={exportIds.length}>
        {exportIds.length === 0 ? (
          <EmptyState title={t('audit.noExports')} />
        ) : (
          <Stack gap="sm">
            {exportIds.map((id) => (
              <ExportJob key={id} exportId={id} />
            ))}
          </Stack>
        )}
      </Card>
    </Stack>
  );
}
