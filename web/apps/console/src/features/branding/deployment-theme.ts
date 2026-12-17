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
 *
 * DIRECTION. La console importe la direction « nuit électrique » de graal-night (filets teintés, bouton
 * principal en dégradé, boutons et libellés en mono, filet d'aurore sous la barre du haut), qui n'est pas
 * limitée par `data-theme`. Un thème de déploiement qui n'hérite PAS de graal-night (Diametral hérite de
 * `graal`) ne la veut pas : la console pose alors `<html data-direction="plain">`, l'interrupteur de
 * @graalsystems/themes 0.2.0 (en attendant, son équivalent local est dans `styles/app.css`).
 * Le thème résolu ne dit pas de qui il hérite (`resolve()` retire `extends`) ; seul l'en-tête que
 * `graal-theme folder` écrit en tête de `theme.css` le dit : `/* … theme "x" (extends graal-night) — … *\/`.
 * La console le lit : graal-night (ou un thème dont l'id EST graal-night) garde la direction, tout autre
 * parent l'éteint, et un en-tête absent ou illisible aussi. Limite : l'en-tête ne nomme que le parent
 * DIRECT ; un thème qui hérite d'un fichier (`"extends": "./x.json"`) lui-même fils de graal-night est lu
 * comme sans direction.
 *
 * LOGO. Un logo de thème est soit un logotype (le nom dessiné dedans, plus large que haut), soit un simple
 * symbole (Diametral : un carré). Le thème ne le dit pas : la console mesure l'image avant le premier rendu
 * (proportions intrinsèques, bornées par la même attente) et, pour un symbole, affiche le nom du produit à
 * côté. Une image qu'on ne mesure pas à temps reste traitée en logotype, le comportement d'avant.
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
  /** `night` : le thème hérite de graal-night et garde sa direction ; `plain` : `<html data-direction="plain">`. */
  direction: Direction;
  /** `symbol` : un logo sans nom, à côté duquel la console écrit le nom du produit. */
  logoShape?: LogoShape;
};

export type Direction = 'night' | 'plain';
export type LogoShape = 'symbol' | 'logotype';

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
  delete document.documentElement.dataset['direction'];
}

/** Le thème qui porte la direction « nuit électrique ». */
const NIGHT_THEME = 'graal-night';

/** L'en-tête de `theme.css` écrit par @graalsystems/theme : `/* @graalsystems/theme 0.1.0 — theme "x" (extends y) — … *\/`. */
const CSS_HEADER_PARENT = /^\/\* @graalsystems\/theme \S+ — theme "[^"]*" \(extends ([^)]+)\) — /u;

/** Le parent nommé par l'en-tête d'une feuille de thème, `undefined` si l'en-tête n'en nomme pas. */
export function themeCssParent(css: string): string | undefined {
  return CSS_HEADER_PARENT.exec(css.trimStart())?.[1]?.trim();
}

/** La direction d'un thème : celle de la nuit s'il EST graal-night ou s'il en hérite directement. */
export const directionOf = (id: string, parent: string | undefined): Direction =>
  id === NIGHT_THEME || parent === NIGHT_THEME ? 'night' : 'plain';

/** Lit l'en-tête de `theme.css` ; toute erreur (réseau, délai, corps déjà lu) rend `undefined`. */
async function readCssParent(href: string, signal: AbortSignal): Promise<string | undefined> {
  try {
    const response = await fetch(href, { signal, cache: 'no-cache' });
    return response.ok ? themeCssParent(await response.text()) : undefined;
  } catch {
    return undefined;
  }
}

/** Au-delà de ce rapport largeur / hauteur, un logo est un logotype (le nom y est dessiné). */
const SYMBOL_MAX_RATIO = 1.5;

/** Un symbole (à peu près carré) ou un logotype (large), d'après des proportions ; rien si elles sont inconnues. */
export function logoShapeOf(width: number, height: number): LogoShape | undefined {
  if (!(width > 0 && height > 0)) return undefined;
  return width / height <= SYMBOL_MAX_RATIO ? 'symbol' : 'logotype';
}

/** Ce qui mesure un logo (injecté par les tests : jsdom ne décode pas d'image). */
export type LogoProbe = (src: string) => Promise<LogoShape | undefined>;

/**
 * La forme d'un logo d'après ses proportions : ses dimensions intrinsèques, sinon (un SVG qui n'a qu'une
 * `viewBox`, selon le navigateur) sa boîte posée hors écran à une hauteur fixe. `undefined` si l'image ne
 * se décode pas.
 */
export const probeLogoShape: LogoProbe = async (src) => {
  const image = new Image();
  image.src = src;
  try {
    await image.decode();
  } catch {
    return undefined;
  }
  const natural = logoShapeOf(image.naturalWidth, image.naturalHeight);
  if (natural) return natural;
  image.style.cssText = 'position:absolute;visibility:hidden;height:100px;width:auto';
  document.body.append(image);
  const box = image.getBoundingClientRect();
  image.remove();
  return logoShapeOf(box.width, box.height);
};

/** `promise`, ou `undefined` au bout de `ms`. */
const within = <T>(promise: Promise<T>, ms: number): Promise<T | undefined> =>
  new Promise((resolve) => {
    const timer = setTimeout(() => resolve(undefined), ms);
    promise.then(
      (value) => {
        clearTimeout(timer);
        resolve(value);
      },
      () => {
        clearTimeout(timer);
        resolve(undefined);
      },
    );
  });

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

function appliedOf(theme: ResolvedTheme, path: string): Omit<DeploymentTheme, 'direction'> {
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
  probeLogo: LogoProbe = probeLogoShape,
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
    const files = appliedOf(theme, folderPath(base));
    const remaining = Math.max(0, deadline - Date.now());
    // La feuille, son en-tête (le parent du thème) et les proportions du logo, en même temps.
    const logo = files.logo ?? files.logoDark;
    const [ready, parent, logoShape] = await Promise.all([
      loadStylesheet(`${base}/theme.css`, remaining),
      readCssParent(`${base}/theme.css`, controller.signal),
      logo ? within(probeLogo(logo), remaining) : Promise.resolve(undefined),
    ]);
    if (!ready) return undefined;
    applied = { ...files, direction: directionOf(files.id, parent), ...(logoShape ? { logoShape } : {}) };
    const root = document.documentElement;
    root.dataset['theme'] = applied.id;
    if (applied.direction === 'plain') root.dataset['direction'] = 'plain';
    else delete root.dataset['direction'];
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

/**
 * Vrai sous un thème de déploiement qui n'hérite pas de graal-night (`<html data-direction="plain">`) : la
 * console est « plate », sans les teintes d'accent de ses propres blocs (barre latérale).
 */
export const isPlainDirection = (theme: DeploymentTheme | undefined = applied): boolean =>
  theme?.direction === 'plain';

/** Le logo du thème de déploiement pour un mode : celui du mode, sinon celui qui sert aux deux. */
export function deploymentLogo(mode: Mode, theme: DeploymentTheme | undefined = applied): string | undefined {
  if (!theme) return undefined;
  return mode === 'dark' ? (theme.logoDark ?? theme.logo) : (theme.logo ?? theme.logoDark);
}

/**
 * Ce que la barre latérale et la page de connexion affichent quand ni le locataire ni son domaine n'ont de
 * marque : le logo du thème seul quand c'est un logotype (le nom y est déjà), le logo ET le nom du produit
 * quand c'est un simple symbole, le nom du produit seul sans logo.
 */
export function deploymentBrand(
  mode: Mode,
  theme: DeploymentTheme | undefined = applied,
): { brandName?: string; logoUrl?: string } | undefined {
  if (!theme) return undefined;
  const logoUrl = deploymentLogo(mode, theme);
  if (!logoUrl) return { brandName: theme.productName };
  return theme.logoShape === 'symbol' ? { logoUrl, brandName: theme.productName } : { logoUrl };
}

/**
 * La marque de la barre latérale : celle du locataire (marque blanche), le thème de déploiement derrière.
 * Le nom du produit (thème à logo-symbole) ne s'écrit jamais à côté du logo d'un locataire.
 */
export function brandBehind(
  tenant: { brandName?: string | undefined; logoUrl?: string | undefined },
  deployed: { brandName?: string; logoUrl?: string } | undefined,
): { name: string | undefined; logoUrl: string | undefined } {
  return {
    name: tenant.brandName ?? (tenant.logoUrl ? undefined : deployed?.brandName),
    logoUrl: tenant.logoUrl ?? deployed?.logoUrl,
  };
}
