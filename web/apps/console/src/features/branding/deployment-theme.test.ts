// SPDX-License-Identifier: Apache-2.0
import type { ResolvedTheme } from '@graalsystems/theme';
// The design system's "acme" example theme, as `graal-theme folder` writes `theme.resolved.json`
// (file paths `/<file>`).
import acmeRaw from '@graalsystems/themes/example/folder/theme.resolved.json?raw';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { resetRuntimeEnv } from '@/lib/env';
import { applyStoredTheme } from '@/theme/theme-provider';
import {
  brandBehind,
  DEPLOYMENT_THEME_LINK_ID,
  deploymentBrand,
  deploymentLogo,
  deploymentTheme,
  logoShapeOf,
  prefetchDeploymentTheme,
  resetDeploymentTheme,
  themeCssParent,
} from './deployment-theme';
import { applyPublicBrand, DEFAULT_TITLE } from './host-brand';
import { BRANDED_TOKEN } from './use-branding';

const acme = (): ResolvedTheme => JSON.parse(acmeRaw) as ResolvedTheme;
const json = (body: unknown, status = 200) =>
  new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
const BLACK = `#${'000000'}`;
const TEAL = `#${'0F766E'}`;

/**
 * jsdom does not load stylesheets: what the browser would do is played here. `outcome`
 * "load" or "error" answers the theme sheet; "never" never answers (silent network).
 */
function stylesheetOutcome(outcome: 'load' | 'error' | 'never') {
  const observer = new MutationObserver((records) => {
    for (const record of records) {
      for (const node of Array.from(record.addedNodes)) {
        if (node instanceof HTMLLinkElement && node.rel === 'stylesheet' && outcome !== 'never') {
          queueMicrotask(() => node.dispatchEvent(new Event(outcome)));
        }
      }
    }
  });
  observer.observe(document.head, { childList: true });
  return () => observer.disconnect();
}

function reset() {
  resetDeploymentTheme();
  document.title = DEFAULT_TITLE;
  const root = document.documentElement;
  root.removeAttribute('data-theme');
  root.removeAttribute('data-mode');
  root.removeAttribute('data-direction');
  root.style.removeProperty(BRANDED_TOKEN);
  document.head.querySelectorAll('link[rel="icon"]').forEach((node) => node.remove());
  localStorage.clear();
  window.__GRAAL_ENV__ = { apiUrl: '/api', themeUrl: '/theme' };
  resetRuntimeEnv();
}

describe('deployment theme (GRAAL_THEME_URL)', () => {
  let stop = () => undefined as void;
  beforeEach(reset);
  afterEach(() => {
    stop();
    vi.restoreAllMocks();
  });

  it('a resolved and valid theme is applied before rendering: stylesheet, data-theme, title, favicon, logo', async () => {
    stop = stylesheetOutcome('load');
    const fetchMock = vi.spyOn(globalThis, 'fetch').mockResolvedValue(json(acme()));
    const theme = await prefetchDeploymentTheme();
    expect(String(fetchMock.mock.calls[0]?.[0])).toBe(`${window.location.origin}/theme/theme.resolved.json`);
    expect(theme?.id).toBe('acme');
    expect(deploymentTheme()).toEqual(theme);
    expect(document.documentElement.dataset['theme']).toBe('acme');
    expect(document.title).toBe('Acme Data');
    const link = document.getElementById(DEPLOYMENT_THEME_LINK_ID) as HTMLLinkElement;
    expect(link.rel).toBe('stylesheet');
    expect(link.getAttribute('href')).toBe(`${window.location.origin}/theme/theme.css`);
    expect(document.querySelector('link[rel="icon"]')?.getAttribute('href')).toBe('/theme/favicon.svg');
    // The theme's `/<file>` paths are brought under the folder's URL.
    // The logo follows the mode: the dark one on dark, the light one on light.
    expect(deploymentLogo('dark')).toBe('/theme/acme-logo-dark.svg');
    expect(deploymentLogo('light')).toBe('/theme/acme-logo.svg');
    expect(deploymentBrand('dark')).toEqual({ logoUrl: '/theme/acme-logo-dark.svg' });
  });

  it('files are rebased on the folder URL, even when it has a prefix and a trailing `/`', async () => {
    stop = stylesheetOutcome('load');
    const fetchMock = vi.spyOn(globalThis, 'fetch').mockResolvedValue(json(acme()));
    await prefetchDeploymentTheme('/console/theme/');
    expect(String(fetchMock.mock.calls[0]?.[0])).toBe(
      `${window.location.origin}/console/theme/theme.resolved.json`,
    );
    expect(deploymentLogo('light')).toBe('/console/theme/acme-logo.svg');
    expect(document.querySelector('link[rel="icon"]')?.getAttribute('href')).toBe(
      '/console/theme/favicon.svg',
    );
  });

  it('a file path that is not a plain name (host, subfolder, dot) is discarded without refusing the theme', async () => {
    stop = stylesheetOutcome('load');
    const hostile = acme();
    // These three paths pass the @graalsystems/theme schema: only the console stops them.
    hostile.logo = '//evil.example/logo.svg';
    hostile.logo_dark = '/api/v1/brand/other/logo.svg';
    hostile.favicon = '/.';
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(json(hostile));
    const theme = await prefetchDeploymentTheme();
    expect(theme?.id).toBe('acme');
    expect(theme).not.toHaveProperty('logo');
    expect(theme).not.toHaveProperty('logoDark');
    expect(theme).not.toHaveProperty('favicon');
    expect(document.querySelector('link[rel="icon"]')).toBeNull();
    expect(deploymentBrand('dark')).toEqual({ brandName: 'Acme Data' });
  });

  it('without a logo, the deployment branding is the product name', async () => {
    stop = stylesheetOutcome('load');
    const bare = acme();
    delete bare.logo;
    delete bare.logo_dark;
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(json(bare));
    await prefetchDeploymentTheme();
    expect(deploymentBrand('dark')).toEqual({ brandName: 'Acme Data' });
  });

  it('applyStoredTheme keeps the deployment theme and takes its default mode when nothing is remembered', async () => {
    stop = stylesheetOutcome('load');
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(json(acme()));
    await prefetchDeploymentTheme();
    expect(applyStoredTheme()).toMatchObject({ mode: 'light', preference: 'light' });
    expect(document.documentElement.dataset['theme']).toBe('acme');
    expect(document.documentElement.dataset['mode']).toBe('light');
    // The user's remembered choice stays in charge of the mode.
    localStorage.setItem('graal.theme', JSON.stringify({ theme: 'graal-night', mode: 'dark' }));
    expect(applyStoredTheme()).toMatchObject({ mode: 'dark' });
    expect(document.documentElement.dataset['theme']).toBe('acme');
  });

  it('the tenant’s primary color applies on top, and the deployment title stays the fallback', async () => {
    stop = stylesheetOutcome('load');
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(json(acme()));
    await prefetchDeploymentTheme();
    applyPublicBrand({ brandName: 'Énergie Démo', primaryColor: TEAL });
    expect(document.documentElement.dataset['theme']).toBe('acme');
    expect(document.documentElement.style.getPropertyValue(BRANDED_TOKEN)).toBe(TEAL);
    expect(document.title).toBe('Énergie Démo');
    applyPublicBrand(undefined);
    expect(document.documentElement.style.getPropertyValue(BRANDED_TOKEN)).toBe('');
    expect(document.title).toBe('Acme Data');
  });

  describe('refusals: the console keeps its original theme and nothing is set', () => {
    const untouched = () => {
      expect(deploymentTheme()).toBeUndefined();
      expect(document.getElementById(DEPLOYMENT_THEME_LINK_ID)).toBeNull();
      expect(document.documentElement.dataset['theme']).toBeUndefined();
      expect(document.title).toBe(DEFAULT_TITLE);
      expect(document.querySelector('link[rel="icon"]')).toBeNull();
    };

    it('a theme invalid against the schema (a color that is not one) is refused', async () => {
      stop = stylesheetOutcome('load');
      const invalid = acme();
      invalid.tokens.dark['primary'] = 'rouge';
      vi.spyOn(globalThis, 'fetch').mockResolvedValue(json(invalid));
      await expect(prefetchDeploymentTheme()).resolves.toBeUndefined();
      untouched();
    });

    it('a theme that passes the schema but breaks the contrast budget is refused', async () => {
      stop = stylesheetOutcome('load');
      const unreadable = acme();
      // Black accent text on the dark background: the @graalsystems/theme budget rejects it.
      unreadable.tokens.dark['primary-text'] = BLACK;
      vi.spyOn(globalThis, 'fetch').mockResolvedValue(json(unreadable));
      await expect(prefetchDeploymentTheme()).resolves.toBeUndefined();
      untouched();
    });

    it('a file path with `..` does not pass validation: the theme is refused', async () => {
      stop = stylesheetOutcome('load');
      const traversal = acme();
      traversal.logo = '/../logo.svg';
      vi.spyOn(globalThis, 'fetch').mockResolvedValue(json(traversal));
      await expect(prefetchDeploymentTheme()).resolves.toBeUndefined();
      untouched();
    });

    it('a missing theme.resolved.json (404), HTML (SPA fallback) or a theme that is not an object leave the default', async () => {
      stop = stylesheetOutcome('load');
      const fetchMock = vi.spyOn(globalThis, 'fetch');
      fetchMock.mockResolvedValueOnce(new Response('', { status: 404 }));
      await expect(prefetchDeploymentTheme()).resolves.toBeUndefined();
      fetchMock.mockResolvedValueOnce(new Response('<!doctype html><title>graal</title>', { status: 200 }));
      await expect(prefetchDeploymentTheme()).resolves.toBeUndefined();
      fetchMock.mockResolvedValueOnce(json(['not', 'a', 'theme']));
      await expect(prefetchDeploymentTheme()).resolves.toBeUndefined();
      fetchMock.mockRejectedValueOnce(new TypeError('réseau'));
      await expect(prefetchDeploymentTheme()).resolves.toBeUndefined();
      untouched();
    });

    it('a theme.css stylesheet that does not load gets the theme refused, its tag is removed', async () => {
      stop = stylesheetOutcome('error');
      vi.spyOn(globalThis, 'fetch').mockResolvedValue(json(acme()));
      await expect(prefetchDeploymentTheme()).resolves.toBeUndefined();
      untouched();
    });

    it('a URL from another origin or an empty one triggers no request', async () => {
      const fetchMock = vi.spyOn(globalThis, 'fetch');
      await expect(prefetchDeploymentTheme('https://cdn.example.org/theme')).resolves.toBeUndefined();
      await expect(prefetchDeploymentTheme('')).resolves.toBeUndefined();
      expect(fetchMock).not.toHaveBeenCalled();
      untouched();
    });
  });

  describe('bounded delay: a silent folder does not hold up the page', () => {
    it('theme.resolved.json that does not answer: fallback after at most timeoutMs', async () => {
      vi.spyOn(globalThis, 'fetch').mockImplementation(
        (_url, init) =>
          new Promise((_resolve, reject) => {
            init?.signal?.addEventListener('abort', () => reject(new DOMException('abort', 'AbortError')));
          }),
      );
      await expect(prefetchDeploymentTheme('/theme', 20)).resolves.toBeUndefined();
      expect(deploymentTheme()).toBeUndefined();
      expect(document.documentElement.dataset['theme']).toBeUndefined();
    });

    it('theme.css that never answers: fallback after the same delay, theme not applied', async () => {
      stop = stylesheetOutcome('never');
      vi.spyOn(globalThis, 'fetch').mockResolvedValue(json(acme()));
      await expect(prefetchDeploymentTheme('/theme', 50)).resolves.toBeUndefined();
      expect(deploymentTheme()).toBeUndefined();
      expect(document.getElementById(DEPLOYMENT_THEME_LINK_ID)).toBeNull();
      expect(document.documentElement.dataset['theme']).toBeUndefined();
    });
  });
});

/** The header that `graal-theme folder` writes at the top of `theme.css`. */
const cssHeader = (id: string, parent: string) =>
  `/* @graalsystems/theme 0.1.0 — theme "${id}" (extends ${parent}) — generated, do not edit */\n[data-theme="${id}"]{}\n`;

/** The served folder: `theme.resolved.json`, then `theme.css` whose header names `parent`. */
function serveFolder(theme: ResolvedTheme, css: string | undefined) {
  return vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
    const url = String(input);
    if (url.endsWith('/theme.resolved.json')) return Promise.resolve(json(theme));
    if (url.endsWith('/theme.css') && css !== undefined)
      return Promise.resolve(new Response(css, { status: 200, headers: { 'Content-Type': 'text/css' } }));
    return Promise.resolve(new Response('', { status: 404 }));
  });
}

describe('“electric night” direction under a deployment theme', () => {
  let stop = () => undefined as void;
  beforeEach(reset);
  afterEach(() => {
    stop();
    vi.restoreAllMocks();
  });

  it('a theme inheriting from graal (Diametral) turns the direction off: <html data-direction="plain">', async () => {
    stop = stylesheetOutcome('load');
    serveFolder(acme(), cssHeader('acme', 'graal'));
    const theme = await prefetchDeploymentTheme();
    expect(theme?.direction).toBe('plain');
    expect(document.documentElement.dataset['direction']).toBe('plain');
  });

  it('a theme inheriting from graal-night keeps the direction: no attribute', async () => {
    stop = stylesheetOutcome('load');
    document.documentElement.dataset['direction'] = 'plain';
    serveFolder(acme(), cssHeader('acme', 'graal-night'));
    const theme = await prefetchDeploymentTheme();
    expect(theme?.direction).toBe('night');
    expect(document.documentElement.hasAttribute('data-direction')).toBe(false);
  });

  it('graal-night itself keeps the direction, even without a readable header', async () => {
    stop = stylesheetOutcome('load');
    serveFolder({ ...acme(), id: 'graal-night' }, '');
    await prefetchDeploymentTheme();
    expect(document.documentElement.hasAttribute('data-direction')).toBe(false);
  });

  it('a missing header, a file parent or an unreadable stylesheet turn the direction off', async () => {
    for (const css of ['[data-theme="acme"]{}', cssHeader('acme', './diametral.json'), undefined]) {
      reset();
      stop();
      stop = stylesheetOutcome('load');
      vi.restoreAllMocks();
      serveFolder(acme(), css);
      await prefetchDeploymentTheme();
      expect(document.documentElement.dataset['direction']).toBe('plain');
    }
  });

  it('without a deployment theme (refused or absent), nothing is set: the console stays in graal-night', async () => {
    stop = stylesheetOutcome('error');
    serveFolder(acme(), cssHeader('acme', 'graal'));
    await expect(prefetchDeploymentTheme()).resolves.toBeUndefined();
    expect(document.documentElement.hasAttribute('data-direction')).toBe(false);
  });

  it('resetDeploymentTheme retire l’attribut', async () => {
    stop = stylesheetOutcome('load');
    serveFolder(acme(), cssHeader('acme', 'graal'));
    await prefetchDeploymentTheme();
    resetDeploymentTheme();
    expect(document.documentElement.hasAttribute('data-direction')).toBe(false);
  });

  it('reads the parent from the header written by @graalsystems/theme, nothing else', () => {
    expect(themeCssParent(cssHeader('diametral', 'graal'))).toBe('graal');
    expect(themeCssParent(`\n${cssHeader('x', 'graal-night')}`)).toBe('graal-night');
    expect(
      themeCssParent('/* @graalsystems/theme 0.1.0 — theme "graal" — generated, do not edit */'),
    ).toBeUndefined();
    expect(themeCssParent('body{}/* (extends graal-night) */')).toBeUndefined();
  });
});

describe('deployment theme logo: symbol or logotype', () => {
  let stop = () => undefined as void;
  beforeEach(reset);
  afterEach(() => {
    stop();
    vi.restoreAllMocks();
  });

  it('a roughly square logo is a symbol, a wide logo a logotype', () => {
    expect(logoShapeOf(56, 56)).toBe('symbol');
    expect(logoShapeOf(150, 100)).toBe('symbol');
    expect(logoShapeOf(160, 40)).toBe('logotype');
    expect(logoShapeOf(0, 0)).toBeUndefined();
  });

  it('a symbol logo: the deployment branding is the logo AND the product name', async () => {
    stop = stylesheetOutcome('load');
    serveFolder(acme(), cssHeader('acme', 'graal'));
    const probe = vi.fn().mockResolvedValue('symbol');
    const theme = await prefetchDeploymentTheme('/theme', 2500, probe);
    expect(probe).toHaveBeenCalledWith('/theme/acme-logo.svg');
    expect(theme?.logoShape).toBe('symbol');
    expect(deploymentBrand('light')).toEqual({ logoUrl: '/theme/acme-logo.svg', brandName: 'Acme Data' });
    expect(deploymentBrand('dark')).toEqual({ logoUrl: '/theme/acme-logo-dark.svg', brandName: 'Acme Data' });
  });

  it('a logotype, or a logo that cannot be measured in time: the logo alone, as before', async () => {
    stop = stylesheetOutcome('load');
    serveFolder(acme(), cssHeader('acme', 'graal'));
    await prefetchDeploymentTheme('/theme', 2500, () => Promise.resolve('logotype'));
    expect(deploymentBrand('light')).toEqual({ logoUrl: '/theme/acme-logo.svg' });
    reset();
    await prefetchDeploymentTheme('/theme', 50, () => new Promise(() => undefined));
    expect(deploymentTheme()?.id).toBe('acme');
    expect(deploymentBrand('light')).toEqual({ logoUrl: '/theme/acme-logo.svg' });
  });

  it('the sidebar: the product name next to the symbol, never next to a tenant’s logo', () => {
    const deployed = { logoUrl: '/theme/mark.svg', brandName: 'Graal Data Platform' };
    expect(brandBehind({}, deployed)).toEqual({ name: 'Graal Data Platform', logoUrl: '/theme/mark.svg' });
    expect(brandBehind({ logoUrl: '/api/v1/brand/t/logo' }, deployed)).toEqual({
      name: undefined,
      logoUrl: '/api/v1/brand/t/logo',
    });
    expect(brandBehind({ brandName: 'Énergie Démo' }, deployed)).toEqual({
      name: 'Énergie Démo',
      logoUrl: '/theme/mark.svg',
    });
    expect(brandBehind({}, undefined)).toEqual({ name: undefined, logoUrl: undefined });
  });
});
