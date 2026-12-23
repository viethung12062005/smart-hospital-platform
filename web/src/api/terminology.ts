import type { CodeableConcept } from '@medplum/fhirtypes';
import { load } from 'js-yaml';
// A single source shared with the backend: read the contract file directly, do not copy the code catalog by hand.
import raw from '../../../contracts/terminology/code-systems.yaml?raw';
import { ICD10_VI } from './icd10Vi';

interface CodeSystemFile {
  codeSystems: Record<string, { url: string; concepts: Record<string, string> }>;
}

const file = load(raw) as CodeSystemFile;

export interface Concept {
  readonly code: string;
  readonly display: string;
}

function concepts(system: string): Concept[] {
  const cs = file.codeSystems[system];
  if (!cs) throw new Error(`Missing code system ${system} in contracts/terminology/code-systems.yaml`);
  return Object.entries(cs.concepts).map(([code, display]) => ({ code: String(code), display }));
}

export function systemUrl(system: string): string {
  return file.codeSystems[system]?.url ?? '';
}

export const SPECIALTIES = concepts('specialty');
export const CANCEL_REASONS = concepts('cancel-reason');

export function specialtyName(code: string | undefined): string {
  return SPECIALTIES.find((s) => s.code === code)?.display ?? code ?? '';
}

/** The document types the server accepts for an upload (D1). */
export const DOCUMENT_TYPES = concepts('loinc-document-types');

/** The ICD-10 codes the server accepts for a Condition (contracts/terminology icd10-subset). */
export const ICD10 = concepts('icd10-subset');

const ICD10_EN_MAP = new Map<string, string>(ICD10.map((c) => [c.code, c.display]));

export function stripVietnameseAccents(s: string): string {
  return s
    .normalize('NFD')
    .replace(/[\u0300-\u036f]/g, '')
    .replace(/đ/g, 'd')
    .replace(/Đ/g, 'D');
}

/** Localized ICD-10 display name for a code (`vi` uses standard Vietnamese clinical terminology; `en` uses WHO English). */
export function icd10Display(code: string | undefined, lang = 'vi'): string | undefined {
  if (!code) return undefined;
  if (lang.toLowerCase().startsWith('en')) {
    return ICD10_EN_MAP.get(code) ?? ICD10_VI[code];
  }
  return ICD10_VI[code] ?? ICD10_EN_MAP.get(code);
}

/** Combined code + Vietnamese + accent-stripped Vietnamese + English search text for ICD-10 autocomplete. */
export function icd10SearchText(code: string): string {
  const vi = ICD10_VI[code] ?? '';
  const en = ICD10_EN_MAP.get(code) ?? '';
  return `${code} ${vi} ${stripVietnameseAccents(vi)} ${en}`.toLowerCase();
}

/**
 * Display text for a FHIR Condition.code: preserves custom clinical text when already written in Vietnamese,
 * and translates catalog English ICD-10 labels (`Diarrhoea and gastroenteritis...`) into Vietnamese when in `vi` locale.
 */
export function conditionCodeDisplay(concept: CodeableConcept | undefined, lang = 'vi'): string {
  if (!concept) return '';
  const code = concept.coding?.[0]?.code;
  const raw = concept.text ?? concept.coding?.[0]?.display;
  const isEn = lang.toLowerCase().startsWith('en');
  if (!isEn) {
    if (!raw || raw === code || (code && raw === ICD10_EN_MAP.get(code))) {
      return (code ? ICD10_VI[code] : undefined) ?? raw ?? code ?? '';
    }
    return raw;
  }
  if (!raw || raw === code || (code && raw === ICD10_VI[code])) {
    return (code ? ICD10_EN_MAP.get(code) : undefined) ?? raw ?? code ?? '';
  }
  return raw;
}

/** Translate a raw ICD-10 English catalog string or bare ICD-10 code if it matches `icd10-subset` (for Timeline items). */
export function translateKnownIcd10Title(title: string | undefined, lang = 'vi'): string | undefined {
  if (!title) return title;
  if (lang.toLowerCase().startsWith('en')) return title;
  if (ICD10_VI[title]) return ICD10_VI[title];
  for (const [code, en] of ICD10_EN_MAP.entries()) {
    if (title === en) return ICD10_VI[code] ?? title;
    if (title === `${code} · ${en}` || title === `${code} - ${en}`) {
      return `${code} · ${ICD10_VI[code] ?? en}`;
    }
  }
  return title;
}
