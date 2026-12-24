import { Alert, Button, Group, NumberInput, SimpleGrid, Stack, Textarea, TextInput } from '@mantine/core';
import type { Encounter } from '@medplum/fhirtypes';
import { notifications } from '@mantine/notifications';
import { IconLock, IconStethoscope } from '@tabler/icons-react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useParams } from 'react-router-dom';
import { useAuth } from '@/auth/useAuth';
import { ApiError } from '@/api/client';
import {
  clinicalNote,
  createObservation,
  getEncounter,
  getMe,
  getPatient,
  searchVitalSigns,
  startEncounter,
  updateEncounterNote,
} from '@/api/clinical';
import { formatDateTime, formatName, refId } from '@/api/fhir';
import { PatientBanner } from '@/components/PatientSummary';
import { BackBar, Card, EmptyState, Loading, PageHeader, ProblemAlert, StatusChip } from '@/components/ui';
import { BreakGlassBanner } from './BreakGlass';
import { useBreakGlass } from './breakGlassSessions';
import { AddendumCard, AllergyCard, DiagnosisCard, FinishButton } from './EncounterClinical';
import {
  formatObservationLabel,
  formatObservationReading,
  VITAL_FIELDS,
  vitalObservation,
  type VitalField,
  type VitalInput,
} from './vitals';

/**
 * The encounter screen (WEB-22; US-024, US-025): the doctor starts the visit (C11) and records the reason and the
 * history (C13); a nurse or the doctor records vital signs (C16) with the server's error under the field it concerns.
 * Nothing is editable once the visit is finished (09 C13: use $addendum), nor while the doctor reads the record
 * through a break-glass session (C20 is read-only): the banner is shown and every write action is hidden.
 */
export function EncounterPage() {
  const { t } = useTranslation();
  const { id = '' } = useParams();
  const { user } = useAuth();
  const queryClient = useQueryClient();
  const encounter = useQuery({ queryKey: ['encounter', id], queryFn: () => getEncounter(id) });
  const patientId = refId(encounter.data?.encounter.subject);
  const patient = useQuery({
    queryKey: ['patient', patientId],
    queryFn: () => getPatient(patientId ?? ''),
    enabled: !!patientId,
  });

  const isDoctor = user?.roles.includes('doctor') ?? false;
  const isNurse = user?.roles.includes('nurse') ?? false;
  const me = useQuery({ queryKey: ['me'], queryFn: getMe, enabled: isDoctor });
  const myFhirUser = me.data?.fhirUser ?? user?.fhirUser;
  // a refused refetch (access ended on the server) must not leave the cached visit and its actions on screen
  const refused = encounter.error instanceof ApiError && [403, 404].includes(encounter.error.status);
  const e = refused ? undefined : encounter.data?.encounter;
  const attender = e?.participant?.[0]?.individual?.reference;
  const isAttendingDoctor = isDoctor && Boolean(myFhirUser) && (!attender || attender === myFhirUser);
  const finished = e?.status === 'finished';
  // a break-glass session gives read access only (C20): hide what the server would refuse with 403
  // until the live sessions are known, offer no write action
  const { remainingMs, checking } = useBreakGlass(patientId ?? '');
  const canWrite = !checking && remainingMs === undefined;

  const start = useMutation({
    mutationFn: () => startEncounter(id),
    onSuccess: async () => {
      await queryClient.invalidateQueries({ queryKey: ['encounter', id] });
      void queryClient.invalidateQueries({ queryKey: ['encounters'] });
      void queryClient.invalidateQueries({ queryKey: ['queue'] });
      void queryClient.invalidateQueries({ queryKey: ['home-appointments'] });
      if (patientId) {
        void queryClient.invalidateQueries({ queryKey: ['timeline', patientId] });
      }
    },
  });

  if (encounter.isLoading) return <Loading />;
  return (
    <div className="shp-page">
      {patientId && <BreakGlassBanner patientId={patientId} />}
      <BackBar
        to={patientId ? `/patients/${patientId}` : '/encounters'}
        label={patient.data ? `Hồ sơ: ${formatName(patient.data.name)}` : t('nav.encounters')}
      />
      <PageHeader
        title={t('encounterForm.title')}
        sub={e ? formatDateTime(e.period?.start) : undefined}
        actions={
          e && (
            <Group gap="sm" align="flex-start">
              <div style={{ paddingTop: 4 }}>
                <StatusChip status={e.status} />
              </div>
              {canWrite && isAttendingDoctor && e.status === 'arrived' && (
                <Button loading={start.isPending} onClick={() => start.mutate()}>
                  {t('encounterForm.start')}
                </Button>
              )}
              {canWrite && isAttendingDoctor && e.status === 'in-progress' && patientId && (
                <FinishButton encounterId={id} patientId={patientId} />
              )}
            </Group>
          )
        }
      />
      <ProblemAlert error={encounter.error ?? start.error} />
      {e && (
        <Stack gap="md">
          {patient.data && (
            <PatientBanner
              patient={patient.data}
              actions={
                patientId ? (
                  <Button component={Link} to={`/patients/${patientId}`} size="xs" variant="light">
                    {t('queue.viewPatient')}
                  </Button>
                ) : undefined
              }
            />
          )}
          {canWrite && isAttendingDoctor && e.status === 'arrived' && (
            <Alert
              color="teal"
              variant="light"
              icon={<IconStethoscope size={18} />}
              title="Bệnh nhân đã check-in — Sẵn sàng khám và ghi chẩn đoán"
            >
              Bấm nút <strong>{t('encounterForm.start')}</strong> ở góc phải phía trên để chuyển trạng thái sang{' '}
              <strong>Đang khám</strong>, sau đó ghi nhận <strong>Lý do khám &amp; Bệnh sử</strong>,{' '}
              <strong>Sinh hiệu</strong> và <strong>Chẩn đoán (Mã ICD-10)</strong> ngay bên dưới trước khi kết thúc lượt
              khám.
            </Alert>
          )}
          {finished && (
            <Alert color="gray" variant="light" icon={<IconLock size={16} />}>
              <span>{t('encounterForm.finishedHint')}</span>
            </Alert>
          )}
          <SimpleGrid cols={{ base: 1, lg: 2 }}>
            <Stack gap="md">
              <Card title={t('encounterForm.history')}>
                <NoteForm
                  key={e.id}
                  encounter={e}
                  etag={encounter.data?.etag}
                  patientId={patientId}
                  editable={canWrite && isDoctor && !finished && e.status !== 'cancelled'}
                  onSaved={(saved) => queryClient.setQueryData(['encounter', id], saved)}
                />
              </Card>
              {finished && (
                <Card title={t('clinical.addenda')}>
                  <AddendumCard encounter={e} etag={encounter.data?.etag} editable={canWrite && isDoctor} />
                </Card>
              )}
            </Stack>
            <Card title={t('encounterForm.vitals')}>
              {patientId && (
                <VitalSigns
                  encounterId={id}
                  patientId={patientId}
                  editable={canWrite && (isNurse || isDoctor) && !finished && e.status !== 'cancelled'}
                />
              )}
            </Card>
          </SimpleGrid>
          {patientId && (
            <SimpleGrid cols={{ base: 1, lg: 2 }}>
              <Card title={t('clinical.diagnoses')}>
                <DiagnosisCard
                  encounterId={id}
                  patientId={patientId}
                  editable={canWrite && isDoctor && !finished && e.status !== 'cancelled'}
                />
              </Card>
              <Card title={t('patient.allergies')}>
                <AllergyCard
                  patientId={patientId}
                  editable={canWrite && (isNurse || isDoctor) && !finished && e.status !== 'cancelled'}
                  lockedHint={
                    finished && canWrite && (isNurse || isDoctor)
                      ? 'Phiếu khám này đã kết thúc và được niêm phong hồ sơ. Nếu cần bổ sung tiền sử dị ứng mới cho bệnh nhân, vui lòng cập nhật trong một lượt khám đang mở.'
                      : undefined
                  }
                />
              </Card>
            </SimpleGrid>
          )}
        </Stack>
      )}
    </div>
  );
}

/** C13: reason (text, at most 500 characters) and the history / examination (markdown). */
function NoteForm(props: {
  readonly encounter: Encounter;
  readonly etag: string | undefined;
  readonly patientId?: string;
  readonly editable: boolean;
  readonly onSaved: (saved: { encounter: Encounter; etag?: string }) => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [reason, setReason] = useState(props.encounter.reasonCode?.[0]?.text ?? '');
  const [note, setNote] = useState(clinicalNote(props.encounter));
  const save = useMutation({
    mutationFn: () => updateEncounterNote(props.encounter, props.etag, reason, note),
    onSuccess: (saved) => {
      props.onSaved(saved);
      notifications.show({ color: 'teal', message: t('encounterForm.saved') });
      void queryClient.invalidateQueries({ queryKey: ['encounters'] });
      if (props.patientId) {
        void queryClient.invalidateQueries({ queryKey: ['timeline', props.patientId] });
      }
    },
    onError: (err) => {
      if (err instanceof ApiError && err.status === 412 && props.encounter.id) {
        void queryClient.invalidateQueries({ queryKey: ['encounter', props.encounter.id] });
      }
    },
  });

  return (
    <Stack gap="sm">
      <TextInput
        label={t('encounter.reason')}
        value={reason}
        onChange={(ev) => setReason(ev.currentTarget.value)}
        maxLength={500}
        readOnly={!props.editable}
      />
      <Textarea
        label={t('encounterForm.note')}
        description={
          props.editable
            ? t('encounterForm.noteHint')
            : props.encounter.status !== 'finished'
              ? 'Chế độ chỉ đọc — Lý do khám và bệnh sử lâm sàng do bác sĩ điều trị ghi nhận.'
              : undefined
        }
        value={note}
        onChange={(ev) => setNote(ev.currentTarget.value)}
        autosize
        minRows={5}
        maxLength={20_000}
        readOnly={!props.editable}
      />
      <ProblemAlert error={save.error} />
      {props.editable && (
        <Group justify="flex-end">
          <Button loading={save.isPending} onClick={() => save.mutate()}>
            {t('common.save')}
          </Button>
        </Group>
      )}
    </Stack>
  );
}

/** Typed numbers by field key; blood pressure is held as `systolic` and `diastolic`. */
type Values = Record<string, number | undefined>;

/** What was typed for a field, or undefined when it was left empty (blood pressure needs both numbers). */
function inputOf(field: VitalField, values: Values): VitalInput | undefined {
  if (field.key === 'bloodPressure') {
    const s = values['systolic'];
    const d = values['diastolic'];
    if (s === undefined && d === undefined) return undefined;
    return { systolic: s, diastolic: d };
  }
  return values[field.key];
}

/** C16: one Observation per field, so each refusal is shown under its own field (Done when: per-field errors). */
function VitalSigns(props: { readonly encounterId: string; readonly patientId: string; readonly editable: boolean }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [values, setValues] = useState<Values>({});
  const [errors, setErrors] = useState<Partial<Record<VitalField['key'], string>>>({});
  const recorded = useQuery({
    queryKey: ['vitals', props.patientId],
    queryFn: () => searchVitalSigns(props.patientId),
  });
  const ofThisVisit = (recorded.data ?? []).filter((o) => o.encounter?.reference === `Encounter/${props.encounterId}`);

  const save = useMutation({
    mutationFn: async () => {
      const next: Partial<Record<VitalField['key'], string>> = {};
      const kept: Values = { ...values };
      let saved = 0;
      const now = new Date();
      for (const field of VITAL_FIELDS) {
        const input = inputOf(field, values);
        if (input === undefined) continue;
        if (typeof input !== 'number' && (input.systolic === undefined || input.diastolic === undefined)) {
          next[field.key] = t('vitals.bothBloodPressure');
          continue;
        }
        try {
          await createObservation(vitalObservation(field, input, props.patientId, props.encounterId, now));
          saved++;
          if (field.key === 'bloodPressure') {
            delete kept['systolic'];
            delete kept['diastolic'];
          } else {
            delete kept[field.key];
          }
        } catch (err) {
          next[field.key] =
            err instanceof ApiError && err.code === 'value-out-of-range'
              ? t('vitals.outOfRange')
              : err instanceof Error
                ? err.message
                : String(err);
        }
      }
      return { next, kept, saved };
    },
    onSuccess: async ({ next, kept, saved }) => {
      setErrors(next);
      setValues(kept);
      if (saved > 0) {
        notifications.show({ color: 'teal', message: t('vitals.saved', { count: saved }) });
        await queryClient.invalidateQueries({ queryKey: ['vitals', props.patientId] });
        void queryClient.invalidateQueries({ queryKey: ['patient-summary', props.patientId] });
        void queryClient.invalidateQueries({ queryKey: ['timeline', props.patientId] });
      }
    },
  });

  // a value edited after a refusal clears that field's message
  const set = (key: string, v: number | string) => {
    setValues((cur) => ({ ...cur, [key]: typeof v === 'number' ? v : undefined }));
    const field = key === 'systolic' || key === 'diastolic' ? 'bloodPressure' : key;
    setErrors((cur) => ({ ...cur, [field]: undefined }));
  };
  return (
    <Stack gap="sm">
      {props.editable && (
        <>
          <SimpleGrid cols={{ base: 1, sm: 2 }}>
            {VITAL_FIELDS.filter((f) => f.key !== 'bloodPressure').map((f) => (
              <NumberInput
                key={f.key}
                label={`${t(`vitals.${f.key}`)} (${t(`vitals.unit.${f.key}`)})`}
                value={values[f.key] ?? ''}
                onChange={(v) => set(f.key, v)}
                decimalScale={f.decimals}
                hideControls
                error={errors[f.key]}
              />
            ))}
          </SimpleGrid>
          <Group grow align="flex-start">
            <NumberInput
              label={`${t('vitals.systolic')} (mmHg)`}
              value={values['systolic'] ?? ''}
              onChange={(v) => set('systolic', v)}
              decimalScale={0}
              hideControls
              error={errors.bloodPressure}
            />
            <NumberInput
              label={`${t('vitals.diastolic')} (mmHg)`}
              value={values['diastolic'] ?? ''}
              onChange={(v) => set('diastolic', v)}
              decimalScale={0}
              hideControls
              error={errors.bloodPressure ? ' ' : undefined}
            />
          </Group>
          <Group justify="flex-end">
            <Button loading={save.isPending} onClick={() => save.mutate()}>
              {t('vitals.save')}
            </Button>
          </Group>
        </>
      )}
      <ProblemAlert error={recorded.error} />
      {ofThisVisit.length === 0 ? (
        <EmptyState compact title={t('vitals.none')} />
      ) : (
        <table className="shp-tbl">
          <thead>
            <tr>
              <th>{t('vitals.measure')}</th>
              <th>{t('vitals.value')}</th>
              <th>{t('encounter.period')}</th>
            </tr>
          </thead>
          <tbody>
            {ofThisVisit.map((o) => (
              <tr key={o.id}>
                <td>{formatObservationLabel(o, t)}</td>
                <td className="strong">{formatObservationReading(o, t)}</td>
                <td>{formatDateTime(o.effectiveDateTime)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </Stack>
  );
}
