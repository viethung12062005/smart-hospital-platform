import { Alert, Badge, Button, Group, Stack } from '@mantine/core';
import { IconClipboardPlus, IconHeartbeat, IconShieldExclamation, IconStethoscope } from '@tabler/icons-react';
import { useQuery } from '@tanstack/react-query';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useParams } from 'react-router-dom';
import { ApiError } from '@/api/client';
import { getMe, getPatient, getPatientSummary, searchEncounters } from '@/api/clinical';
import { formatName, formatTime } from '@/api/fhir';
import { participantRef, searchAppointments } from '@/api/scheduling';
import { vnToday } from '@/api/vnTime';
import { PatientBanner, PatientSummary } from '@/components/PatientSummary';
import { BackBar, Loading, ProblemAlert } from '@/components/ui';
import { useAuth } from '@/auth/useAuth';
import { BreakGlassBanner, BreakGlassDialog } from './BreakGlass';
import { PatientDocuments } from './PatientDocuments';
import { PatientTimeline } from './PatientTimeline';
import { PatientAiSummary } from './PatientAiSummary';

/** Patient record: banner, summary (allergies, diagnoses, vital signs), the timeline (WEB-21) and the documents (WEB-25). */
export function PatientDetailPage() {
  const { t } = useTranslation();
  const { id = '' } = useParams();
  const { user } = useAuth();
  const isDoctor = Boolean(user?.roles.includes('doctor'));
  const isNurse = Boolean(user?.roles.includes('nurse'));
  const [breakGlassOpen, setBreakGlassOpen] = useState(false);

  const me = useQuery({ queryKey: ['me'], queryFn: getMe, enabled: isDoctor });
  const patient = useQuery({ queryKey: ['patient', id], queryFn: () => getPatient(id) });
  const summary = useQuery({
    queryKey: ['patient-summary', id],
    queryFn: () => getPatientSummary(id),
    enabled: !!patient.data,
  });
  const encounters = useQuery({
    queryKey: ['encounters', id],
    queryFn: () => searchEncounters({ patient: `Patient/${id}` }),
    enabled: !!patient.data,
  });

  const today = vnToday();
  const todayAppts = useQuery({
    queryKey: ['patient-today-appts', id, today.format('YYYY-MM-DD')],
    queryFn: () =>
      searchAppointments({
        from: today.format('YYYY-MM-DD'),
        to: today.add(1, 'day').format('YYYY-MM-DD'),
      }),
    enabled: isDoctor && !!patient.data,
  });

  const clinicalWorkflowAction = useMemo(() => {
    if (!patient.data) return undefined;
    const patName = formatName(patient.data.name);
    const backState = { backTo: `/patients/${id}`, backLabel: `Hồ sơ: ${patName}` };

    if (isDoctor) {
      const myRef = me.data?.fhirUser ?? user?.fhirUser;
      const myEncounters = (encounters.data ?? []).filter(
        (e) => !myRef || e.participant?.some((p) => p.individual?.reference === myRef),
      );
      const inProgress = myEncounters.find((e) => e.status === 'in-progress');
      if (inProgress?.id) {
        return (
          <Button
            component={Link}
            to={`/encounters/${inProgress.id}`}
            state={backState}
            leftSection={<IconStethoscope size={16} />}
          >
            Tiếp tục khám & Ghi chẩn đoán
          </Button>
        );
      }
      const arrived = myEncounters.find((e) => e.status === 'arrived');
      if (arrived?.id) {
        return (
          <Button
            component={Link}
            to={`/encounters/${arrived.id}`}
            state={backState}
            leftSection={<IconClipboardPlus size={16} />}
          >
            Khám bệnh & Ghi chẩn đoán
          </Button>
        );
      }
      const bookedToday = (todayAppts.data ?? []).find(
        (a) => participantRef(a, 'Patient') === `Patient/${id}` && a.status === 'booked',
      );
      const arrivedApptToday = (todayAppts.data ?? []).find(
        (a) => participantRef(a, 'Patient') === `Patient/${id}` && a.status === 'arrived',
      );
      if (arrivedApptToday) {
        return (
          <Button size="xs" variant="light" onClick={() => void encounters.refetch()}>
            Đã check-in · Tải phiếu khám
          </Button>
        );
      }
      if (bookedToday) {
        return (
          <Group gap="xs">
            <Badge color="orange" variant="light">
              Hẹn {formatTime(bookedToday.start)} · Chờ điều dưỡng Check-in
            </Badge>
            {myEncounters.length > 0 && (
              <Button
                component={Link}
                to={`/encounters?patient=${encodeURIComponent(id)}`}
                state={backState}
                size="xs"
                variant="light"
                leftSection={<IconStethoscope size={14} />}
              >
                Lịch sử lần khám
              </Button>
            )}
          </Group>
        );
      }
      if (myEncounters.length > 0) {
        return (
          <Button
            component={Link}
            to={`/encounters?patient=${encodeURIComponent(id)}`}
            state={backState}
            size="sm"
            variant="light"
            leftSection={<IconStethoscope size={15} />}
          >
            Lịch sử lần khám ({myEncounters.length})
          </Button>
        );
      }
      return undefined;
    }

    if (isNurse) {
      const activeEnc =
        (encounters.data ?? []).find((e) => e.status === 'in-progress') ??
        (encounters.data ?? []).find((e) => e.status === 'arrived');
      if (activeEnc?.id) {
        return (
          <Button
            component={Link}
            to={`/encounters/${activeEnc.id}`}
            state={backState}
            variant="light"
            leftSection={<IconHeartbeat size={16} />}
          >
            Ghi sinh hiệu & Dị ứng
          </Button>
        );
      }
    }
    return undefined;
  }, [isDoctor, isNurse, patient.data, me.data?.fhirUser, user?.fhirUser, encounters, todayAppts.data, id]);

  if (patient.isLoading) return <Loading />;
  // C4 403 without a care relationship (AC-06.2): the doctor may find the patient but not open the record. 09 C4
  // names the code no-care-relationship, 15-authorization §5 names it break-glass-required; both mean the same here.
  const noCare =
    patient.error instanceof ApiError &&
    (patient.error.code === 'no-care-relationship' || patient.error.code === 'break-glass-required');
  if (noCare) {
    return (
      <div className="shp-page">
        <BackBar to="/patients" label={t('nav.patients')} />
        <Alert color="orange" icon={<IconShieldExclamation size={18} />} title={t('patient.noCareTitle')} mb="md">
          {t('patient.noCareHint')}
        </Alert>
        {isDoctor && (
          <>
            <Button color="orange" onClick={() => setBreakGlassOpen(true)}>
              {t('breakGlass.open')}
            </Button>
            <BreakGlassDialog patientId={id} opened={breakGlassOpen} onClose={() => setBreakGlassOpen(false)} />
          </>
        )}
      </div>
    );
  }
  return (
    <div className="shp-page">
      <BreakGlassBanner patientId={id} />
      <BackBar to="/patients" label={t('nav.patients')} />
      <ProblemAlert error={patient.error ?? summary.error} />
      {patient.data && (
        <Stack gap="md">
          <PatientBanner patient={patient.data} actions={clinicalWorkflowAction} />
          {summary.data && <PatientSummary {...summary.data} />}
          {isDoctor && <PatientAiSummary key={`${user?.sub}:${id}`} patientId={id} />}
          <PatientTimeline patientId={id} encounters={encounters.data ?? []} />
          <PatientDocuments patientId={id} />
        </Stack>
      )}
    </div>
  );
}
