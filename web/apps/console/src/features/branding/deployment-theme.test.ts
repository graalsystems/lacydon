// SPDX-License-Identifier: Apache-2.0
import type { ResolvedTheme } from '@graal/theme';
// Le thème d'exemple « acme » du design system, tel que `graal-theme build` l'écrit (thème résolu).
import acmeRaw from '@graal/themes/example/acme.resolved.json?raw';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { resetRuntimeEnv } from '@/lib/env';
import { applyStoredTheme } from '@/theme/theme-provider';
import {
  DEPLOYMENT_THEME_LINK_ID,
  deploymentBrand,
  deploymentLogo,
  deploymentTheme,
  prefetchDeploymentTheme,
  resetDeploymentTheme,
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
    expect(String(fetchMock.mock.calls[0]?.[0])).toBe(`${window.location.origin}/theme/theme.json`);
    expect(theme?.id).toBe('acme');
    expect(deploymentTheme()).toEqual(theme);
    expect(document.documentElement.dataset['theme']).toBe('acme');
    expect(document.title).toBe('Acme Data');
    const link = document.getElementById(DEPLOYMENT_THEME_LINK_ID) as HTMLLinkElement;
    expect(link.rel).toBe('stylesheet');
    expect(link.getAttribute('href')).toBe(`${window.location.origin}/theme/theme.css`);
    expect(document.querySelector('link[rel="icon"]')?.getAttribute('href')).toBe('/favicon.svg');
    // Le logo suit le mode : celui du sombre sur le sombre, celui du clair sur le clair.
    expect(deploymentLogo('dark')).toBe('/acme-logo-dark.svg');
    expect(deploymentLogo('light')).toBe('/acme-logo.svg');
    expect(deploymentBrand('dark')).toEqual({ logoUrl: '/acme-logo-dark.svg' });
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
      // Texte d'accent noir sur le fond sombre : le budget de @graal/theme le refuse.
      unreadable.tokens.dark['primary-text'] = BLACK;
      vi.spyOn(globalThis, 'fetch').mockResolvedValue(json(unreadable));
      await expect(prefetchDeploymentTheme()).resolves.toBeUndefined();
      untouched();
    });

    it('un theme.json absent (404), du HTML (repli SPA) ou un thème qui n’est pas un objet laissent le défaut', async () => {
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
    it('theme.json qui ne répond pas : repli au plus timeoutMs', async () => {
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
