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
