import { Alert, Button, Stack } from '@mantine/core';
import { IconShieldExclamation } from '@tabler/icons-react';
import { useQuery } from '@tanstack/react-query';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useParams } from 'react-router-dom';
import { ApiError } from '@/api/client';
import { getPatient, getPatientSummary, searchEncounters } from '@/api/clinical';
import { PatientBanner, PatientSummary } from '@/components/PatientSummary';
import { Loading, ProblemAlert } from '@/components/ui';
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
  const [breakGlassOpen, setBreakGlassOpen] = useState(false);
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

  if (patient.isLoading) return <Loading />;
  // C4 403 without a care relationship (AC-06.2): the doctor may find the patient but not open the record. 09 C4
  // names the code no-care-relationship, 15-authorization §5 names it break-glass-required; both mean the same here.
  const noCare =
    patient.error instanceof ApiError &&
    (patient.error.code === 'no-care-relationship' || patient.error.code === 'break-glass-required');
  if (noCare) {
    return (
      <div className="shp-page">
        <Alert color="orange" icon={<IconShieldExclamation size={18} />} title={t('patient.noCareTitle')} mb="md">
          {t('patient.noCareHint')}
        </Alert>
        {user?.roles.includes('doctor') && (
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
      <ProblemAlert error={patient.error ?? summary.error} />
      {patient.data && (
        <Stack gap="md">
          <PatientBanner patient={patient.data} />
          {summary.data && <PatientSummary {...summary.data} />}
          {user?.roles.includes('doctor') && <PatientAiSummary key={`${user.sub}:${id}`} patientId={id} />}
          <PatientTimeline patientId={id} encounters={encounters.data ?? []} />
          <PatientDocuments patientId={id} />
        </Stack>
      )}
    </div>
  );
}
