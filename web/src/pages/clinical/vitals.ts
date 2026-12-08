import type { Observation } from '@medplum/fhirtypes';

/**
 * The vital signs a nurse or doctor records on the encounter screen (01 §3 value set, 09 C16). Each field becomes one
 * Observation, so a 422 value-out-of-range from the server belongs to exactly that field. Units are the UCUM codes
 * the server requires; the plausible ranges are checked by the server only (one source of truth).
 */
export interface VitalField {
  readonly key: 'temperature' | 'heartRate' | 'respiratoryRate' | 'spo2' | 'weight' | 'height' | 'bloodPressure';
  /** LOINC code of the Observation (the panel for blood pressure). */
  readonly code: string;
  /** UCUM code sent in valueQuantity.code. */
  readonly unit: string;
  readonly decimals: number;
}

export const LOINC = 'http://loinc.org';
export const UCUM = 'http://unitsofmeasure.org';
export const CATEGORY_SYSTEM = 'http://terminology.hl7.org/CodeSystem/observation-category';
export const BLOOD_PRESSURE_PANEL = '85354-9';
export const SYSTOLIC = '8480-6';
export const DIASTOLIC = '8462-4';

export const VITAL_FIELDS: readonly VitalField[] = [
  { key: 'temperature', code: '8310-5', unit: 'Cel', decimals: 1 },
  { key: 'heartRate', code: '8867-4', unit: '/min', decimals: 0 },
  { key: 'respiratoryRate', code: '9279-1', unit: '/min', decimals: 0 },
  { key: 'spo2', code: '59408-5', unit: '%', decimals: 0 },
  { key: 'bloodPressure', code: BLOOD_PRESSURE_PANEL, unit: 'mm[Hg]', decimals: 0 },
  { key: 'weight', code: '29463-7', unit: 'kg', decimals: 1 },
  { key: 'height', code: '8302-2', unit: 'cm', decimals: 0 },
];

/** What the form holds for one field: one number, or systolic/diastolic for blood pressure. */
export type VitalInput = number | { readonly systolic?: number; readonly diastolic?: number };

const quantity = (value: number, unit: string) => ({ value, unit, system: UCUM, code: unit });

/** The C16 body for one recorded field; the server sets id, performer and interpretation. */
export function vitalObservation(
  field: VitalField,
  input: VitalInput,
  patientId: string,
  encounterId: string,
  effective: Date,
): Observation {
  const base: Observation = {
    resourceType: 'Observation',
    status: 'final',
    category: [{ coding: [{ system: CATEGORY_SYSTEM, code: 'vital-signs' }] }],
    code: { coding: [{ system: LOINC, code: field.code }] },
    subject: { reference: `Patient/${patientId}` },
    encounter: { reference: `Encounter/${encounterId}` },
    effectiveDateTime: effective.toISOString(),
  };
  if (typeof input === 'number') return { ...base, valueQuantity: quantity(input, field.unit) };
  return {
    ...base,
    component: [
      {
        code: { coding: [{ system: LOINC, code: SYSTOLIC }] },
        valueQuantity: quantity(input.systolic ?? 0, field.unit),
      },
      {
        code: { coding: [{ system: LOINC, code: DIASTOLIC }] },
        valueQuantity: quantity(input.diastolic ?? 0, field.unit),
      },
    ],
  };
}

/** The field an Observation was recorded for (to list what this encounter has). */
export function fieldOf(o: Observation): VitalField | undefined {
  const code = o.code?.coding?.[0]?.code;
  return VITAL_FIELDS.find((f) => f.code === code);
}

/** "128/82" for blood pressure, "36.8" otherwise. */
export function vitalValue(o: Observation): string {
  if (o.component?.length) {
    const v = (c: string) => o.component?.find((x) => x.code?.coding?.[0]?.code === c)?.valueQuantity?.value;
    return `${v(SYSTOLIC) ?? '?'}/${v(DIASTOLIC) ?? '?'}`;
  }
  return o.valueQuantity?.value === undefined ? '' : String(o.valueQuantity.value);
}
