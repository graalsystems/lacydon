// SPDX-License-Identifier: Apache-2.0
import type { ResolvedTheme } from '@graalsystems/theme';
// Le thème d'exemple « acme » du design system, tel que `graal-theme folder` écrit `theme.resolved.json`
// (chemins de fichiers `/<fichier>`).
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
 * jsdom ne charge pas les feuilles de style : ce que ferait le navigateur est joué ici. `outcome`
 * « load » ou « error » répond à la feuille du thème ; « never » ne répond jamais (réseau muet).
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

describe('thème de déploiement (GRAAL_THEME_URL)', () => {
  let stop = () => undefined as void;
  beforeEach(reset);
  afterEach(() => {
    stop();
    vi.restoreAllMocks();
  });

  it('un thème résolu et valide est appliqué avant le rendu : feuille, data-theme, titre, favicon, logo', async () => {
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
    // Les chemins `/<fichier>` du thème sont ramenés sous l'URL du dossier.
    // Le logo suit le mode : celui du sombre sur le sombre, celui du clair sur le clair.
    expect(deploymentLogo('dark')).toBe('/theme/acme-logo-dark.svg');
    expect(deploymentLogo('light')).toBe('/theme/acme-logo.svg');
    expect(deploymentBrand('dark')).toEqual({ logoUrl: '/theme/acme-logo-dark.svg' });
  });

  it('les fichiers se rebasent sur l’URL du dossier, même quand elle a un préfixe et un `/` final', async () => {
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

  it('un chemin de fichier qui n’est pas un simple nom (hôte, sous-dossier, point) est écarté sans refuser le thème', async () => {
    stop = stylesheetOutcome('load');
    const hostile = acme();
    // Ces trois chemins passent le schéma de @graalsystems/theme : seule la console les arrête.
    hostile.logo = '//evil.example/logo.svg';
    hostile.logo_dark = '/api/v1/brand/autre/logo.svg';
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

  it('sans logo, la marque du déploiement est le nom du produit', async () => {
    stop = stylesheetOutcome('load');
    const bare = acme();
    delete bare.logo;
    delete bare.logo_dark;
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(json(bare));
    await prefetchDeploymentTheme();
    expect(deploymentBrand('dark')).toEqual({ brandName: 'Acme Data' });
  });

  it('applyStoredTheme garde le thème du déploiement et prend son mode par défaut quand rien n’est mémorisé', async () => {
    stop = stylesheetOutcome('load');
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(json(acme()));
    await prefetchDeploymentTheme();
    expect(applyStoredTheme()).toMatchObject({ mode: 'light', preference: 'light' });
    expect(document.documentElement.dataset['theme']).toBe('acme');
    expect(document.documentElement.dataset['mode']).toBe('light');
    // Le choix mémorisé de l'utilisateur reste maître du mode.
    localStorage.setItem('graal.theme', JSON.stringify({ theme: 'graal-night', mode: 'dark' }));
    expect(applyStoredTheme()).toMatchObject({ mode: 'dark' });
    expect(document.documentElement.dataset['theme']).toBe('acme');
  });

  it('la couleur principale du locataire s’applique par-dessus, et le titre du déploiement reste le repli', async () => {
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

  describe('refus : la console garde son thème d’origine et rien n’est posé', () => {
    const untouched = () => {
      expect(deploymentTheme()).toBeUndefined();
      expect(document.getElementById(DEPLOYMENT_THEME_LINK_ID)).toBeNull();
      expect(document.documentElement.dataset['theme']).toBeUndefined();
      expect(document.title).toBe(DEFAULT_TITLE);
      expect(document.querySelector('link[rel="icon"]')).toBeNull();
    };

    it('un thème invalide au schéma (couleur qui n’en est pas une) est refusé', async () => {
      stop = stylesheetOutcome('load');
      const invalid = acme();
      invalid.tokens.dark['primary'] = 'rouge';
      vi.spyOn(globalThis, 'fetch').mockResolvedValue(json(invalid));
      await expect(prefetchDeploymentTheme()).resolves.toBeUndefined();
      untouched();
    });

    it('un thème qui passe le schéma mais casse le budget de contraste est refusé', async () => {
      stop = stylesheetOutcome('load');
      const unreadable = acme();
      // Texte d'accent noir sur le fond sombre : le budget de @graalsystems/theme le refuse.
      unreadable.tokens.dark['primary-text'] = BLACK;
      vi.spyOn(globalThis, 'fetch').mockResolvedValue(json(unreadable));
      await expect(prefetchDeploymentTheme()).resolves.toBeUndefined();
      untouched();
    });

    it('un chemin de fichier avec `..` ne passe pas la validation : le thème est refusé', async () => {
      stop = stylesheetOutcome('load');
      const traversal = acme();
      traversal.logo = '/../logo.svg';
      vi.spyOn(globalThis, 'fetch').mockResolvedValue(json(traversal));
      await expect(prefetchDeploymentTheme()).resolves.toBeUndefined();
      untouched();
    });

    it('un theme.resolved.json absent (404), du HTML (repli SPA) ou un thème qui n’est pas un objet laissent le défaut', async () => {
      stop = stylesheetOutcome('load');
      const fetchMock = vi.spyOn(globalThis, 'fetch');
      fetchMock.mockResolvedValueOnce(new Response('', { status: 404 }));
      await expect(prefetchDeploymentTheme()).resolves.toBeUndefined();
      fetchMock.mockResolvedValueOnce(new Response('<!doctype html><title>graal</title>', { status: 200 }));
      await expect(prefetchDeploymentTheme()).resolves.toBeUndefined();
      fetchMock.mockResolvedValueOnce(json(['pas', 'un', 'thème']));
      await expect(prefetchDeploymentTheme()).resolves.toBeUndefined();
      fetchMock.mockRejectedValueOnce(new TypeError('réseau'));
      await expect(prefetchDeploymentTheme()).resolves.toBeUndefined();
      untouched();
    });

    it('une feuille theme.css qui ne charge pas fait refuser le thème, sa balise est retirée', async () => {
      stop = stylesheetOutcome('error');
      vi.spyOn(globalThis, 'fetch').mockResolvedValue(json(acme()));
      await expect(prefetchDeploymentTheme()).resolves.toBeUndefined();
      untouched();
    });

    it('une URL d’une autre origine ou vide ne déclenche aucune requête', async () => {
      const fetchMock = vi.spyOn(globalThis, 'fetch');
      await expect(prefetchDeploymentTheme('https://cdn.example.org/theme')).resolves.toBeUndefined();
      await expect(prefetchDeploymentTheme('')).resolves.toBeUndefined();
      expect(fetchMock).not.toHaveBeenCalled();
      untouched();
    });
  });

  describe('délai borné : un dossier muet ne retient pas la page', () => {
    it('theme.resolved.json qui ne répond pas : repli au plus timeoutMs', async () => {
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

    it('theme.css qui ne répond jamais : repli au bout du même délai, thème non appliqué', async () => {
      stop = stylesheetOutcome('never');
      vi.spyOn(globalThis, 'fetch').mockResolvedValue(json(acme()));
      await expect(prefetchDeploymentTheme('/theme', 50)).resolves.toBeUndefined();
      expect(deploymentTheme()).toBeUndefined();
      expect(document.getElementById(DEPLOYMENT_THEME_LINK_ID)).toBeNull();
      expect(document.documentElement.dataset['theme']).toBeUndefined();
    });
  });
});

/** L'en-tête que `graal-theme folder` écrit en tête de `theme.css`. */
const cssHeader = (id: string, parent: string) =>
  `/* @graalsystems/theme 0.1.0 — theme "${id}" (extends ${parent}) — generated, do not edit */\n[data-theme="${id}"]{}\n`;

/** Le dossier servi : `theme.resolved.json`, puis `theme.css` dont l'en-tête nomme `parent`. */
function serveFolder(theme: ResolvedTheme, css: string | undefined) {
  return vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
    const url = String(input);
    if (url.endsWith('/theme.resolved.json')) return Promise.resolve(json(theme));
    if (url.endsWith('/theme.css') && css !== undefined)
      return Promise.resolve(new Response(css, { status: 200, headers: { 'Content-Type': 'text/css' } }));
    return Promise.resolve(new Response('', { status: 404 }));
  });
}

describe('direction « nuit électrique » sous un thème de déploiement', () => {
  let stop = () => undefined as void;
  beforeEach(reset);
  afterEach(() => {
    stop();
    vi.restoreAllMocks();
  });

  it('un thème qui hérite de graal (Diametral) éteint la direction : <html data-direction="plain">', async () => {
    stop = stylesheetOutcome('load');
    serveFolder(acme(), cssHeader('acme', 'graal'));
    const theme = await prefetchDeploymentTheme();
    expect(theme?.direction).toBe('plain');
    expect(document.documentElement.dataset['direction']).toBe('plain');
  });

  it('un thème qui hérite de graal-night garde la direction : aucun attribut', async () => {
    stop = stylesheetOutcome('load');
    document.documentElement.dataset['direction'] = 'plain';
    serveFolder(acme(), cssHeader('acme', 'graal-night'));
    const theme = await prefetchDeploymentTheme();
    expect(theme?.direction).toBe('night');
    expect(document.documentElement.hasAttribute('data-direction')).toBe(false);
  });

  it('graal-night lui-même garde la direction, même sans en-tête lisible', async () => {
    stop = stylesheetOutcome('load');
    serveFolder({ ...acme(), id: 'graal-night' }, '');
    await prefetchDeploymentTheme();
    expect(document.documentElement.hasAttribute('data-direction')).toBe(false);
  });

  it('un en-tête absent, un parent fichier ou une feuille illisible éteignent la direction', async () => {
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

  it('sans thème de déploiement (refusé ou absent), rien n’est posé : la console reste en graal-night', async () => {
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

  it('lit le parent de l’en-tête écrit par @graalsystems/theme, rien d’autre', () => {
    expect(themeCssParent(cssHeader('diametral', 'graal'))).toBe('graal');
    expect(themeCssParent(`\n${cssHeader('x', 'graal-night')}`)).toBe('graal-night');
    expect(
      themeCssParent('/* @graalsystems/theme 0.1.0 — theme "graal" — generated, do not edit */'),
    ).toBeUndefined();
    expect(themeCssParent('body{}/* (extends graal-night) */')).toBeUndefined();
  });
});

describe('logo du thème de déploiement : symbole ou logotype', () => {
  let stop = () => undefined as void;
  beforeEach(reset);
  afterEach(() => {
    stop();
    vi.restoreAllMocks();
  });

  it('un logo à peu près carré est un symbole, un logo large un logotype', () => {
    expect(logoShapeOf(56, 56)).toBe('symbol');
    expect(logoShapeOf(150, 100)).toBe('symbol');
    expect(logoShapeOf(160, 40)).toBe('logotype');
    expect(logoShapeOf(0, 0)).toBeUndefined();
  });

  it('un logo-symbole : la marque du déploiement est le logo ET le nom du produit', async () => {
    stop = stylesheetOutcome('load');
    serveFolder(acme(), cssHeader('acme', 'graal'));
    const probe = vi.fn().mockResolvedValue('symbol');
    const theme = await prefetchDeploymentTheme('/theme', 2500, probe);
    expect(probe).toHaveBeenCalledWith('/theme/acme-logo.svg');
    expect(theme?.logoShape).toBe('symbol');
    expect(deploymentBrand('light')).toEqual({ logoUrl: '/theme/acme-logo.svg', brandName: 'Acme Data' });
    expect(deploymentBrand('dark')).toEqual({ logoUrl: '/theme/acme-logo-dark.svg', brandName: 'Acme Data' });
  });

  it('un logotype, ou un logo qu’on ne mesure pas à temps : le logo seul, comme avant', async () => {
    stop = stylesheetOutcome('load');
    serveFolder(acme(), cssHeader('acme', 'graal'));
    await prefetchDeploymentTheme('/theme', 2500, () => Promise.resolve('logotype'));
    expect(deploymentBrand('light')).toEqual({ logoUrl: '/theme/acme-logo.svg' });
    reset();
    await prefetchDeploymentTheme('/theme', 50, () => new Promise(() => undefined));
    expect(deploymentTheme()?.id).toBe('acme');
    expect(deploymentBrand('light')).toEqual({ logoUrl: '/theme/acme-logo.svg' });
  });

  it('la barre latérale : le nom du produit à côté du symbole, jamais à côté du logo d’un locataire', () => {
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
