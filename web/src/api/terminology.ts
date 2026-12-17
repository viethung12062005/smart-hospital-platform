import { load } from 'js-yaml';
// A single source shared with the backend: read the contract file directly, do not copy the code catalog by hand.
import raw from '../../../contracts/terminology/code-systems.yaml?raw';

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
