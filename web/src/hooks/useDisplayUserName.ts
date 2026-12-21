import { useQuery, useQueryClient } from '@tanstack/react-query';
import type { Patient } from '@medplum/fhirtypes';
import { getMe, getPatient, searchPractitioners } from '@/api/clinical';
import { formatName } from '@/api/fhir';
import { isUuid } from '@/auth/session';
import { useAuth } from '@/auth/useAuth';

/**
 * Resolves the signed-in user's human-readable Vietnamese display name:
 * 1) `me.data.name` from `GET /api/v1/me` when non-empty and not a UUID;
 * 2) Linked FHIR `Patient/{id}` or `Practitioner/{id}` name for clinical/patient roles
 *    (`admin` and `dpo` never call `/fhir/Patient`);
 * 3) `user.name` from OIDC claims if non-UUID, else `'Tài khoản mới'`.
 */
export function useDisplayUserName(): string {
  const { user } = useAuth();
  const queryClient = useQueryClient();
  const roles = user?.roles ?? [];
  const isPatient = roles.includes('patient');
  const isDoctor = roles.includes('doctor');
  const isNurse = roles.includes('nurse');
  const canQueryMe = Boolean(user) && (isPatient || isDoctor || isNurse);

  const me = useQuery({
    queryKey: ['me'],
    queryFn: getMe,
    enabled: canQueryMe,
  });

  const meName = me.data?.name?.trim();
  const validMeName = meName && !isUuid(meName) ? meName : undefined;

  const fhirUser = me.data?.fhirUser ?? user?.fhirUser;
  const patientId = isPatient && fhirUser?.startsWith('Patient/') ? fhirUser.slice('Patient/'.length) : undefined;
  const practitionerId =
    (isDoctor || isNurse) && fhirUser?.startsWith('Practitioner/') ? fhirUser.slice('Practitioner/'.length) : undefined;

  const cachedVersioned = patientId
    ? queryClient.getQueryData<{ patient: Patient; etag?: string }>(['patient-versioned', patientId])?.patient
    : undefined;

  const ownPatient = useQuery({
    queryKey: ['patient', patientId],
    queryFn: () => getPatient(patientId!),
    enabled: Boolean(user) && isPatient && Boolean(patientId) && !validMeName && !cachedVersioned,
    staleTime: 5 * 60_000,
    retry: false,
  });

  const practitioners = useQuery({
    queryKey: ['practitioners'],
    queryFn: searchPractitioners,
    enabled: Boolean(user) && (isDoctor || isNurse) && Boolean(practitionerId) && !validMeName,
    staleTime: 5 * 60_000,
    retry: false,
  });

  if (!user) return '';
  if (validMeName) return validMeName;

  if (patientId) {
    const patName = formatName((cachedVersioned ?? ownPatient.data)?.name).trim();
    if (patName && !isUuid(patName)) return patName;
  }

  if (practitionerId) {
    const found = (practitioners.data ?? []).find((p) => p.id === practitionerId);
    const pracName = formatName(found?.name).trim();
    if (pracName && !isUuid(pracName)) return pracName;
  }

  const fallback = user.name?.trim();
  if (fallback && !isUuid(fallback)) return fallback;
  return 'Tài khoản mới';
}
