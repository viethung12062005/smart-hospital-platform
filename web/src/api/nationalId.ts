import type { Patient } from '@medplum/fhirtypes';

/** CLN-30 / 09-api-clinical §2 (C5): national ID (CCCD) identifier system and extensions. */
export const CCCD_SYSTEM = 'urn:shp:cccd';
export const CCCD_CONSENT_URL = 'https://shp.example.org/fhir/StructureDefinition/national-id-consent';
export const CCCD_REASON_URL = 'https://shp.example.org/fhir/StructureDefinition/national-id-reason';
export const CCCD_REASON_MIN = 10;
export const CCCD_REASON_MAX = 200;

export function isValidCccdFormat(value: string): boolean {
  return /^\d{12}$/.test(value.trim());
}

export function maskCccd(number: string): string {
  const trimmed = number.trim();
  return `********${trimmed.slice(-4)}`;
}

export function isMaskedCccd(value: string | undefined): boolean {
  return !!value && value.startsWith('*');
}

export function cccdValueOf(patient: Patient | undefined): string | undefined {
  return patient?.identifier?.find((i) => i.system === CCCD_SYSTEM)?.value;
}

/**
 * CCCD digit 4 encodes century and gender (0/1: 1900s male/female, 2/3: 2000s, 4/5: 2100s...),
 * and digits 5-6 encode the two-digit birth year.
 */
export function decodeCccd(number: string): { gender: 'male' | 'female'; birthYear: number } | undefined {
  const trimmed = number.trim();
  if (!isValidCccdFormat(trimmed)) return undefined;
  const code = Number(trimmed[3]);
  const birthYear = 1900 + Math.floor(code / 2) * 100 + Number(trimmed.slice(4, 6));
  const gender = code % 2 === 0 ? 'male' : 'female';
  return { gender, birthYear };
}

export interface CccdMismatch {
  readonly hasMismatch: boolean;
  readonly genderMismatch: boolean;
  readonly birthYearMismatch: boolean;
  readonly decodedGender: 'male' | 'female';
  readonly decodedBirthYear: number;
  readonly recordGender: Patient['gender'];
  readonly recordBirthYear?: number;
}

export function checkCccdMismatch(number: string, patient: Patient): CccdMismatch | undefined {
  const decoded = decodeCccd(number);
  if (!decoded) return undefined;
  const recordBirthYear = patient.birthDate ? Number(patient.birthDate.slice(0, 4)) : undefined;
  const genderMismatch = patient.gender !== decoded.gender;
  const birthYearMismatch =
    recordBirthYear === undefined || Number.isNaN(recordBirthYear) || recordBirthYear !== decoded.birthYear;
  return {
    hasMismatch: genderMismatch || birthYearMismatch,
    genderMismatch,
    birthYearMismatch,
    decodedGender: decoded.gender,
    decodedBirthYear: decoded.birthYear,
    recordGender: patient.gender,
    recordBirthYear,
  };
}

/** Return a copy of {@code patient} with {@code identifier[cccd]} set for C5 PUT. */
export function withCccdIdentifier(
  patient: Patient,
  input: { readonly number: string; readonly consent: boolean; readonly reason?: string },
): Patient {
  const rest = (patient.identifier ?? []).filter((i) => i.system !== CCCD_SYSTEM);
  const reason = input.reason?.trim();
  return {
    ...patient,
    identifier: [
      ...rest,
      {
        system: CCCD_SYSTEM,
        value: input.number.trim(),
        extension: [
          { url: CCCD_CONSENT_URL, valueBoolean: input.consent },
          ...(reason ? [{ url: CCCD_REASON_URL, valueString: reason }] : []),
        ],
      },
    ],
  };
}
