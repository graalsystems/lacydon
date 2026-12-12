// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
// `?raw` : le test tourne sous jsdom, sans les types Node (tsconfig.app.json ne les inclut pas).
import indexHtml from '../../index.html?raw';
import { applyStoredTheme } from './theme-provider';
import { DEFAULT_MODE, DEFAULT_THEME } from './themes';

describe('source unique du thème', () => {
  it('index.html ne fige ni thème ni mode', () => {
    // Le thème par défaut tient dans la seule constante DEFAULT_THEME (src/theme/themes.ts) :
    // un data-theme en dur ici serait une 2e source.
    expect(indexHtml).not.toMatch(/data-theme=/);
    expect(indexHtml).not.toMatch(/data-mode=/);
  });

  it('applyStoredTheme pose DEFAULT_THEME (graal-night, sombre) quand rien n’est mémorisé', () => {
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

  it('respecte un mode mémorisé', () => {
    localStorage.setItem('graal.theme', JSON.stringify({ theme: 'graal-night', mode: 'light' }));
    expect(applyStoredTheme()).toEqual({ theme: 'graal-night', mode: 'light', preference: 'light' });
    expect(document.documentElement.dataset['mode']).toBe('light');
    localStorage.clear();
  });

  it('un thème retiré (or, ultraviolet, signal, graal) retombe sur le défaut sans erreur, le mode est gardé', () => {
    for (const legacy of ['or', 'ultraviolet', 'signal', 'graal']) {
      localStorage.setItem('graal.theme', JSON.stringify({ theme: legacy, mode: 'light' }));
      expect(applyStoredTheme()).toEqual({ theme: DEFAULT_THEME, mode: 'light', preference: 'light' });
      expect(document.documentElement.dataset['theme']).toBe(DEFAULT_THEME);
    }
    localStorage.setItem('graal.theme', 'pas du json');
    expect(applyStoredTheme().theme).toBe(DEFAULT_THEME);
    localStorage.clear();
  });

  it('« system » suit la préférence du système (sombre sans matchMedia)', () => {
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
