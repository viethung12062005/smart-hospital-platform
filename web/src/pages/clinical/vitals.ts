import type { Observation } from '@medplum/fhirtypes';
import type { TFunction } from 'i18next';
import { conceptText } from '@/api/fhir';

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
  if (code === '2708-6') return VITAL_FIELDS.find((f) => f.key === 'spo2');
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

const LOINC_I18N_KEY: Readonly<Record<string, string>> = {
  '85354-9': 'vitals.bloodPressure',
  '8480-6': 'vitals.systolic',
  '8462-4': 'vitals.diastolic',
  '8867-4': 'vitals.heartRate',
  '8310-5': 'vitals.temperature',
  '59408-5': 'vitals.spo2',
  '2708-6': 'vitals.spo2',
  '9279-1': 'vitals.respiratoryRate',
  '29463-7': 'vitals.weight',
  '8302-2': 'vitals.height',
};

const LOINC_LAB_VI: Readonly<Record<string, string>> = {
  '39156-5': 'Chỉ số BMI',
  '2339-0': 'Đường huyết (Glucose máu)',
  '2345-7': 'Đường huyết (Glucose huyết thanh)',
  '1558-6': 'Đường huyết lúc đói',
  '4548-4': 'HbA1c',
  '2093-3': 'Cholesterol toàn phần',
  '2571-8': 'Triglyceride',
  '2085-9': 'HDL-Cholesterol',
  '13457-7': 'LDL-Cholesterol',
  '2160-0': 'Creatinine huyết thanh',
  '33914-3': 'Độ lọc cầu thận (eGFR)',
  '718-7': 'Hemoglobin',
};

const ENGLISH_VITAL_ALIASES: Readonly<Record<string, string>> = {
  'blood pressure': 'vitals.bloodPressure',
  'blood pressure panel': 'vitals.bloodPressure',
  'blood pressure panel with all children optional': 'vitals.bloodPressure',
  'systolic blood pressure': 'vitals.systolic',
  'diastolic blood pressure': 'vitals.diastolic',
  'heart rate': 'vitals.heartRate',
  'body temperature': 'vitals.temperature',
  'respiratory rate': 'vitals.respiratoryRate',
  'oxygen saturation': 'vitals.spo2',
  'oxygen saturation in arterial blood': 'vitals.spo2',
  'oxygen saturation in arterial blood by pulse oximetry': 'vitals.spo2',
  'oxygen saturation by pulse oximetry': 'vitals.spo2',
  'body weight': 'vitals.weight',
  'body height': 'vitals.height',
};

/** Translate a LOINC code or raw English LOINC vital name into localized UI text if known. */
export function translateObservationName(codeOrTitle: string | undefined, t: TFunction): string | undefined {
  if (!codeOrTitle) return undefined;
  const trimmed = codeOrTitle.trim();
  const byCode = LOINC_I18N_KEY[trimmed];
  if (byCode) return t(byCode);
  if (LOINC_LAB_VI[trimmed]) return LOINC_LAB_VI[trimmed];
  const normalized = trimmed.replace(/\s*\([^)]*\)\s*$/, '').toLowerCase();
  const byAlias = ENGLISH_VITAL_ALIASES[normalized];
  if (byAlias) return t(byAlias);
  if (normalized === 'body mass index' || normalized === 'body mass index (bmi)') return 'Chỉ số BMI';
  return undefined;
}

/** Human-readable unit (`Cel` -> `°C`, `mm[Hg]` -> `mmHg`, `/min` -> `lần/phút` in vi). */
export function normalizeVitalUnit(unit: string | undefined, t: TFunction): string {
  if (!unit) return '';
  if (unit === 'Cel') return '°C';
  if (unit === 'mm[Hg]') return 'mmHg';
  if (unit === '/min') return t('vitals.unit.heartRate');
  if (unit === 'kg/m2') return 'kg/m²';
  return unit;
}

export function formatObservationLabel(o: Observation, t: TFunction): string {
  const code = o.code?.coding?.[0]?.code;
  const byCode = translateObservationName(code, t);
  if (byCode) return byCode;
  const raw = conceptText(o.code);
  return translateObservationName(raw, t) ?? (raw || code || '');
}

export function formatObservationReading(o: Observation, t: TFunction): string {
  if (o.component && o.component.length >= 2) {
    const sys = o.component.find((c) => c.code?.coding?.some((cd) => cd.code === SYSTOLIC)) ?? o.component[0];
    const dia = o.component.find((c) => c.code?.coding?.some((cd) => cd.code === DIASTOLIC)) ?? o.component[1];
    const sVal = sys?.valueQuantity?.value;
    const dVal = dia?.valueQuantity?.value;
    const unit = normalizeVitalUnit(sys?.valueQuantity?.unit ?? dia?.valueQuantity?.unit ?? 'mm[Hg]', t);
    if (sVal !== undefined && dVal !== undefined) {
      return `${sVal}/${dVal} ${unit}`.trim();
    }
  }
  if (o.valueQuantity?.value !== undefined) {
    const unit = normalizeVitalUnit(o.valueQuantity.unit ?? o.valueQuantity.code, t);
    return `${o.valueQuantity.value} ${unit}`.trim();
  }
  return o.valueString ?? (conceptText(o.valueCodeableConcept) || '—');
}

export interface LatestVitalRow {
  readonly key: string;
  readonly label: string;
  readonly value: string;
  readonly time?: string;
}

const VITAL_DISPLAY_ORDER = [
  'bloodPressure',
  'systolic',
  'diastolic',
  'heartRate',
  'temperature',
  'spo2',
  'respiratoryRate',
  'weight',
  'height',
  '39156-5',
] as const;

function obsTimestampMs(o: Observation): number {
  const iso = o.effectiveDateTime ?? o.effectivePeriod?.start ?? o.issued;
  const ms = iso ? Date.parse(iso) : Number.NaN;
  return Number.isNaN(ms) ? 0 : ms;
}

function obsTimeIso(o: Observation): string | undefined {
  return o.effectiveDateTime ?? o.effectivePeriod?.start ?? o.issued;
}

/**
 * Collapse historical vital-sign Observations into at most ONE latest reading per vital type,
 * pairing standalone systolic (`8480-6`) + diastolic (`8462-4`) from the same visit/window into `Huyết áp: 135/85 mmHg`.
 */
export function summarizeLatestVitals(vitals: readonly Observation[], t: TFunction): LatestVitalRow[] {
  const valid = vitals
    .filter((o) => o.status !== 'entered-in-error')
    .slice()
    .sort((a, b) => obsTimestampMs(b) - obsTimestampMs(a));

  const rowsByKey = new Map<string, LatestVitalRow>();

  const latestPanel = valid.find((o) => o.code?.coding?.[0]?.code === BLOOD_PRESSURE_PANEL);
  const latestSys = valid.find((o) => o.code?.coding?.[0]?.code === SYSTOLIC);
  const latestDia = valid.find((o) => o.code?.coding?.[0]?.code === DIASTOLIC);

  const canPairStandalone =
    latestSys &&
    latestDia &&
    latestSys.valueQuantity?.value !== undefined &&
    latestDia.valueQuantity?.value !== undefined &&
    ((latestSys.encounter?.reference && latestSys.encounter.reference === latestDia.encounter?.reference) ||
      Math.abs(obsTimestampMs(latestSys) - obsTimestampMs(latestDia)) <= 15 * 60_000);

  if (canPairStandalone && latestSys && latestDia) {
    const pairMs = Math.max(obsTimestampMs(latestSys), obsTimestampMs(latestDia));
    const panelMs = latestPanel ? obsTimestampMs(latestPanel) : -1;
    if (!latestPanel || pairMs >= panelMs) {
      const unit = normalizeVitalUnit(latestSys.valueQuantity?.unit ?? latestDia.valueQuantity?.unit ?? 'mm[Hg]', t);
      rowsByKey.set('bloodPressure', {
        key: 'bloodPressure',
        label: t('vitals.bloodPressure'),
        value: `${latestSys.valueQuantity!.value}/${latestDia.valueQuantity!.value} ${unit}`.trim(),
        time: obsTimeIso(latestSys) ?? obsTimeIso(latestDia),
      });
    } else {
      rowsByKey.set('bloodPressure', {
        key: 'bloodPressure',
        label: t('vitals.bloodPressure'),
        value: formatObservationReading(latestPanel, t),
        time: obsTimeIso(latestPanel),
      });
    }
  } else if (latestPanel) {
    rowsByKey.set('bloodPressure', {
      key: 'bloodPressure',
      label: t('vitals.bloodPressure'),
      value: formatObservationReading(latestPanel, t),
      time: obsTimeIso(latestPanel),
    });
  } else {
    if (latestSys) {
      rowsByKey.set('systolic', {
        key: 'systolic',
        label: t('vitals.systolic'),
        value: formatObservationReading(latestSys, t),
        time: obsTimeIso(latestSys),
      });
    }
    if (latestDia) {
      rowsByKey.set('diastolic', {
        key: 'diastolic',
        label: t('vitals.diastolic'),
        value: formatObservationReading(latestDia, t),
        time: obsTimeIso(latestDia),
      });
    }
  }

  for (const o of valid) {
    const code = o.code?.coding?.[0]?.code;
    if (code === BLOOD_PRESSURE_PANEL || code === SYSTOLIC || code === DIASTOLIC) continue;
    const f = fieldOf(o);
    const canonicalKey = f ? f.key : (code ?? (conceptText(o.code).toLowerCase() || o.id || 'obs'));
    if (rowsByKey.has(canonicalKey)) continue;
    rowsByKey.set(canonicalKey, {
      key: canonicalKey,
      label: formatObservationLabel(o, t),
      value: formatObservationReading(o, t),
      time: obsTimeIso(o),
    });
  }

  const ordered: LatestVitalRow[] = [];
  for (const k of VITAL_DISPLAY_ORDER) {
    const r = rowsByKey.get(k);
    if (r) {
      ordered.push(r);
      rowsByKey.delete(k);
    }
  }
  for (const r of rowsByKey.values()) {
    ordered.push(r);
  }
  return ordered;
}
