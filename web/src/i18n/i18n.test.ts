import { afterEach, describe, expect, it, vi as vitest } from 'vitest';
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
  afterEach(() => {
    setLanguage('vi');
    localStorage.removeItem('shp.lang');
  });

  it('follows the language the user chose (WCAG 3.1.1)', () => {
    setLanguage('en');
    expect(document.documentElement.lang).toBe('en');
    setLanguage('vi');
    expect(document.documentElement.lang).toBe('vi');
  });

  it('initializes from saved localStorage shp.lang=en on module load', async () => {
    localStorage.setItem('shp.lang', 'en');
    document.documentElement.lang = '';
    vitest.resetModules();
    const mod = await import('./index');
    expect(mod.currentLang()).toBe('en');
    expect(document.documentElement.lang).toBe('en');
  });
});
