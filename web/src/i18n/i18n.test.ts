import { describe, expect, it } from 'vitest';
import { en } from './en';
import { vi } from './vi';
import { setLanguage } from './index';

function leafKeys(node: Record<string, unknown>, prefix = ''): string[] {
  return Object.entries(node).flatMap(([key, value]) => {
    const path = prefix ? `${prefix}.${key}` : key;
    return value && typeof value === 'object' ? leafKeys(value as Record<string, unknown>, path) : [path];
  });
}

describe('translations', () => {
  it('have the same keys in vi and en', () => {
    expect(leafKeys(en).sort()).toEqual(leafKeys(vi).sort());
  });
});

describe('document language', () => {
  it('follows the language the user chose (WCAG 3.1.1)', () => {
    setLanguage('en');
    expect(document.documentElement.lang).toBe('en');
    setLanguage('vi');
    expect(document.documentElement.lang).toBe('vi');
  });
});
