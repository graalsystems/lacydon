// SPDX-License-Identifier: Apache-2.0
import type { Mode, ResolvedTheme } from '@graalsystems/theme';
import { runtimeEnv } from '@/lib/env';

/**
 * Thème de déploiement : l'opérateur monte tel quel un dossier (`console.theme.configMap` du chart, servi
 * sur `/theme/`) construit par `graal-theme folder` : `theme.resolved.json` — le thème RÉSOLU de
 * @graalsystems/theme —, `theme.css`, sa feuille, et à plat les fichiers qu'ils citent (logos, favicon, polices).
 * La console le lit avant le premier rendu, comme
 * `prefetchHostBrand` lit la marque d'un domaine personnalisé, et borne l'attente de la même façon :
 * un dossier absent, lent, invalide ou une feuille qui ne charge pas laissent le thème graal d'origine.
 *
 * Ce qui est posé : la feuille (`<link rel="stylesheet">`), `<html data-theme>`, le titre, le favicon et le
 * logo (lus par `deploymentBrand`, que la barre latérale et la page de connexion affichent derrière la
 * marque du locataire). La couleur principale du locataire (`applyPrimaryColor`) s'applique par-dessus,
 * puisqu'elle est posée plus tard, en ligne sur `<html>`.
 *
 * Les chemins des fichiers du thème (`logo`, `logo_dark`, `favicon`) sont écrits `/<fichier>` : la console
 * les ramène sous l'URL du dossier. Ce qui n'est pas un simple nom de fichier (un sous-dossier, `..`, une
 * URL absolue, `//hôte/…`) est écarté : l'élément manque, le thème reste appliqué.
 *
 * Une URL d'une autre origine est refusée : la CSP de l'image (`style-src 'self'`, `connect-src 'self'`)
 * la bloquerait de toute façon, et un thème n'a pas à décider d'où la console charge ses feuilles.
 */

/** Ce que la console retient d'un thème de déploiement appliqué. */
export type DeploymentTheme = {
  id: string;
  productName: string;
  defaultMode: Mode;
  /** Logo dessiné sur le mode clair ; seul, il sert aux deux modes. */
  logo?: string;
  /** Logo dessiné sur le mode sombre ; seul, il sert aux deux modes. */
  logoDark?: string;
  favicon?: string;
};

export const DEPLOYMENT_THEME_LINK_ID = 'graal-deployment-theme';
/** Attente maximale de `theme.resolved.json` puis de `theme.css`, comme `prefetchHostBrand`. */
export const DEPLOYMENT_THEME_TIMEOUT_MS = 2500;

let applied: DeploymentTheme | undefined;

/** Le thème de déploiement appliqué, `undefined` tant qu'il n'y en a pas (ou s'il a été refusé). */
export const deploymentTheme = (): DeploymentTheme | undefined => applied;

/** Tests uniquement : oublie le thème appliqué et retire sa feuille. */
export function resetDeploymentTheme(): void {
  applied = undefined;
  document.getElementById(DEPLOYMENT_THEME_LINK_ID)?.remove();
}

/** L'URL du dossier (origine et chemin), ou `undefined` si elle est vide, mal formée ou d'une autre origine. */
function themeBase(themeUrl: string): string | undefined {
  const value = themeUrl.trim();
  if (!value) return undefined;
  try {
    const url = new URL(value, window.location.href);
    if (url.origin !== window.location.origin) return undefined;
    return `${url.origin}${url.pathname.replace(/\/+$/u, '')}`;
  } catch {
    return undefined;
  }
}

/** Un simple nom de fichier : ni séparateur, ni `?`, `#`, `%`, `:`, ni caractère de contrôle, ni `.` / `..`. */
const PLAIN_FILE_NAME = /^(?!\.{1,2}$)(?!.*\p{Cc})[^/\\?#%:]+$/u;

/**
 * Le fichier du thème `/<nom>` ramené sous le dossier (`<chemin du dossier>/<nom>`), ou rien si ce qui
 * reste après le `/` de tête n'est pas un simple nom de fichier : jamais une URL absolue, jamais `..`.
 */
function folderAsset(path: string, value: string | undefined): string | undefined {
  if (value === undefined) return undefined;
  const name = value.startsWith('/') ? value.slice(1) : value;
  return PLAIN_FILE_NAME.test(name) ? `${path}/${encodeURIComponent(name)}` : undefined;
}

/** Le chemin du dossier, sans origine ni `/` final : `/theme`. */
const folderPath = (base: string): string => new URL(base).pathname.replace(/\/+$/u, '');

function appliedOf(theme: ResolvedTheme, path: string): DeploymentTheme {
  const logo = folderAsset(path, theme.logo);
  const logoDark = folderAsset(path, theme.logo_dark);
  const favicon = folderAsset(path, theme.favicon);
  return {
    id: theme.id,
    productName: theme.product_name,
    defaultMode: theme.default_mode,
    ...(logo ? { logo } : {}),
    ...(logoDark ? { logoDark } : {}),
    ...(favicon ? { favicon } : {}),
  };
}

/** Charge la feuille du thème ; vrai si elle est prête, faux sur erreur ou au bout de `timeoutMs`. */
function loadStylesheet(href: string, timeoutMs: number): Promise<boolean> {
  return new Promise((resolve) => {
    const link = document.createElement('link');
    link.id = DEPLOYMENT_THEME_LINK_ID;
    link.rel = 'stylesheet';
    link.href = href;
    const done = (ok: boolean) => {
      clearTimeout(timer);
      if (!ok) link.remove();
      resolve(ok);
    };
    const timer = setTimeout(() => done(false), timeoutMs);
    link.addEventListener('load', () => done(true), { once: true });
    link.addEventListener('error', () => done(false), { once: true });
    document.head.append(link);
  });
}

/**
 * Lit, valide et applique le thème de déploiement, AVANT le premier rendu. Rend le thème appliqué, ou
 * `undefined` (rien configuré, dossier absent, JSON illisible, thème refusé par `validate`, feuille
 * introuvable, délai dépassé) : la console garde alors son thème d'origine et rien n'a été posé.
 */
export async function prefetchDeploymentTheme(
  themeUrl: string = runtimeEnv().themeUrl,
  timeoutMs: number = DEPLOYMENT_THEME_TIMEOUT_MS,
): Promise<DeploymentTheme | undefined> {
  const base = themeBase(themeUrl);
  if (!base) return undefined;
  const controller = new AbortController();
  const deadline = Date.now() + timeoutMs;
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    const response = await fetch(`${base}/theme.resolved.json`, {
      signal: controller.signal,
      cache: 'no-cache',
    });
    if (!response.ok) return undefined;
    const body: unknown = await response.json();
    // Import dynamique : le validateur (schémas, budget de contraste) n'entre pas dans le bundle d'une
    // console sans thème de déploiement.
    const { hasErrors, validate } = await import('@graalsystems/theme');
    // Un thème servi est un thème RÉSOLU ; un refus (schéma, budget de contraste) ne s'applique jamais.
    if (hasErrors(validate(body))) return undefined;
    const theme = body as ResolvedTheme;
    const ready = await loadStylesheet(`${base}/theme.css`, Math.max(0, deadline - Date.now()));
    if (!ready) return undefined;
    applied = appliedOf(theme, folderPath(base));
    const root = document.documentElement;
    root.dataset['theme'] = applied.id;
    document.title = applied.productName;
    if (applied.favicon) {
      const link = document.querySelector<HTMLLinkElement>('link[rel="icon"]');
      const icon = link ?? Object.assign(document.createElement('link'), { rel: 'icon' });
      icon.removeAttribute('type');
      icon.href = applied.favicon;
      if (!link) document.head.append(icon);
    }
    return applied;
  } catch {
    return undefined;
  } finally {
    clearTimeout(timer);
  }
}

/** Le logo du thème de déploiement pour un mode : celui du mode, sinon celui qui sert aux deux. */
export function deploymentLogo(mode: Mode, theme: DeploymentTheme | undefined = applied): string | undefined {
  if (!theme) return undefined;
  return mode === 'dark' ? (theme.logoDark ?? theme.logo) : (theme.logo ?? theme.logoDark);
}

/**
 * Ce que la barre latérale et la page de connexion affichent quand ni le locataire ni son domaine n'ont de
 * marque : le logo du thème (un logo de déploiement est un logotype complet, sans nom à côté), sinon le
 * nom du produit.
 */
export function deploymentBrand(
  mode: Mode,
  theme: DeploymentTheme | undefined = applied,
): { brandName?: string; logoUrl?: string } | undefined {
  if (!theme) return undefined;
  const logoUrl = deploymentLogo(mode, theme);
  return logoUrl ? { logoUrl } : { brandName: theme.productName };
}
