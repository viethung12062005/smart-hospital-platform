/// <reference types="node" />
import { readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';

// Read from disk: the test config has `css: false`, which empties a CSS import.
const css = readFileSync('src/styles/tokens.css', 'utf8');

describe('slot buttons', () => {
  it('keeps the selected style while the pointer is still over the button', () => {
    const selected = document.createElement('button');
    selected.className = 'shp-slot is-on';
    const hoverRules = [...css.matchAll(/^(\.shp-slot[^{,]*:hover[^{,]*)\{/gm)].map((m) => m[1]!.trim());

    expect(hoverRules.length).toBeGreaterThan(0);
    // A hover rule outranks .shp-slot.is-on, so it must not select the chosen button at all.
    expect(hoverRules.filter((rule) => selected.matches(rule.replace(':hover', '')))).toEqual([]);
  });
});

/** WCAG 2.x contrast ratio between two #rrggbb colors. */
function contrast(a: string, b: string): number {
  const luminance = (hex: string) => {
    const [r, g, b2] = [1, 3, 5].map((i) => {
      const c = parseInt(hex.slice(i, i + 2), 16) / 255;
      return c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4;
    });
    return 0.2126 * r! + 0.7152 * g! + 0.0722 * b2!;
  };
  const [hi, lo] = [luminance(a), luminance(b)].sort((x, y) => y - x);
  return (hi! + 0.05) / (lo! + 0.05);
}

describe('status chips', () => {
  it('keep the warn chip text readable on its background (WCAG 1.4.3, 4.5:1)', () => {
    const token = (name: string) => {
      const match = css.match(new RegExp(`--${name}:\\s*(#[0-9a-fA-F]{6})`));
      expect(match, `token --${name}`).not.toBeNull();
      return match![1]!;
    };
    const rule = css.match(/\.shp-chip--warn\s*\{([^}]*)\}/)![1]!;
    const text = rule.match(/color:\s*var\(--([\w-]+)\)/)![1]!;
    const background = rule.match(/background:\s*var\(--([\w-]+)\)/)![1]!;

    expect(contrast(token(text), token(background))).toBeGreaterThanOrEqual(4.5);
  });
});
