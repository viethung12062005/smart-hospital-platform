import { describe, expect, it } from 'vitest';
import { ICD10_VI } from './icd10Vi';
import { CANCEL_REASONS, conditionCodeDisplay, ICD10, SPECIALTIES, specialtyName, systemUrl } from './terminology';

describe('code catalogs read from contracts/terminology', () => {
  it('has every specialty and cancellation reason', () => {
    expect(SPECIALTIES.length).toBeGreaterThanOrEqual(12);
    expect(SPECIALTIES.map((s) => s.code)).toContain('cardiology');
    expect(CANCEL_REASONS.map((r) => r.code)).toContain('patient-request');
  });

  it('looks up the display name and the code system URL', () => {
    expect(specialtyName('cardiology')).toBe('Tim mạch');
    expect(specialtyName('khong-co')).toBe('khong-co');
    expect(systemUrl('specialty')).toBe('https://shp.example.org/fhir/CodeSystem/specialty');
  });

  it('maps 100% of ICD-10 catalog codes to Vietnamese and preserves custom clinical text', () => {
    const missing = ICD10.filter((c) => !ICD10_VI[c.code]?.trim()).map((c) => c.code);
    expect(missing).toEqual([]);
    expect(
      conditionCodeDisplay(
        { coding: [{ code: 'A09', display: 'Diarrhoea and gastroenteritis of presumed infectious origin' }] },
        'vi',
      ),
    ).toBe('Tiêu chảy và viêm dạ dày-ruột nghi do nhiễm khuẩn');
    expect(conditionCodeDisplay({ coding: [{ code: 'I10' }], text: 'Tăng huyết áp từ bản ghi gốc' }, 'vi')).toBe(
      'Tăng huyết áp từ bản ghi gốc',
    );
  });
});
