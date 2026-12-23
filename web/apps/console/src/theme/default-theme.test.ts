// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
// `?raw`: the test runs under jsdom, without Node types (tsconfig.app.json does not include them).
import indexHtml from '../../index.html?raw';
import { applyStoredTheme } from './theme-provider';
import { DEFAULT_MODE, DEFAULT_THEME } from './themes';

describe('single source of the theme', () => {
  it('index.html fixes neither theme nor mode', () => {
    // The default theme is held by the DEFAULT_THEME constant alone (src/theme/themes.ts):
    // a hard-coded data-theme here would be a second source.
    expect(indexHtml).not.toMatch(/data-theme=/);
    expect(indexHtml).not.toMatch(/data-mode=/);
  });

  it('applyStoredTheme sets DEFAULT_THEME (graal-night, dark) when nothing is stored', () => {
    localStorage.clear();
    expect(DEFAULT_THEME).toBe('graal-night');
    expect(DEFAULT_MODE).toBe('dark');
    expect(applyStoredTheme()).toEqual({
      theme: DEFAULT_THEME,
      mode: DEFAULT_MODE,
      preference: DEFAULT_MODE,
    });
    expect(document.documentElement.dataset['theme']).toBe(DEFAULT_THEME);
    expect(document.documentElement.dataset['mode']).toBe(DEFAULT_MODE);
  });

  it('respects a stored mode', () => {
    localStorage.setItem('graal.theme', JSON.stringify({ theme: 'graal-night', mode: 'light' }));
    expect(applyStoredTheme()).toEqual({ theme: 'graal-night', mode: 'light', preference: 'light' });
    expect(document.documentElement.dataset['mode']).toBe('light');
    localStorage.clear();
  });

  it('a removed theme (or, ultraviolet, signal, graal) falls back to the default without error, the mode is kept', () => {
    for (const legacy of ['or', 'ultraviolet', 'signal', 'graal']) {
      localStorage.setItem('graal.theme', JSON.stringify({ theme: legacy, mode: 'light' }));
      expect(applyStoredTheme()).toEqual({ theme: DEFAULT_THEME, mode: 'light', preference: 'light' });
      expect(document.documentElement.dataset['theme']).toBe(DEFAULT_THEME);
    }
    localStorage.setItem('graal.theme', 'not json');
    expect(applyStoredTheme().theme).toBe(DEFAULT_THEME);
    localStorage.clear();
  });

  it('“system” follows the system preference (dark without matchMedia)', () => {
    localStorage.setItem('graal.theme', JSON.stringify({ theme: 'graal-night', mode: 'system' }));
    expect(applyStoredTheme()).toEqual({ theme: 'graal-night', mode: 'dark', preference: 'system' });
    const original = window.matchMedia;
    window.matchMedia = ((query: string) =>
      ({
        matches: query.includes('light'),
        addEventListener() {},
        removeEventListener() {},
      }) as unknown as MediaQueryList) as typeof window.matchMedia;
    expect(applyStoredTheme()).toEqual({ theme: 'graal-night', mode: 'light', preference: 'system' });
    window.matchMedia = original;
    localStorage.clear();
  });
});
