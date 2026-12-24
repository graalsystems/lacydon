// SPDX-License-Identifier: Apache-2.0
import type { Mode, ResolvedTheme } from '@graalsystems/theme';
import { runtimeEnv } from '@/lib/env';

/**
 * Deployment theme: the operator mounts as is a folder (the chart's `console.theme.configMap`, served
 * at `/theme/`) built by `graal-theme folder`: `theme.resolved.json` — the RESOLVED theme of
 * @graalsystems/theme —, `theme.css`, its sheet, and flat the files they cite (logos, favicon, fonts).
 * The console reads it before the first render, as
 * `prefetchHostBrand` reads the brand of a custom domain, and bounds the wait in the same way:
 * a folder that is missing, slow or invalid, or a sheet that does not load, leave the original graal theme.
 *
 * What is set: the sheet (`<link rel="stylesheet">`), `<html data-theme>`, the title, the favicon and the
 * logo (read by `deploymentBrand`, which the sidebar and the sign-in page display behind the
 * tenant's brand). The tenant's primary color (`applyPrimaryColor`) applies on top,
 * since it is set later, inline on `<html>`.
 *
 * The paths of the theme files (`logo`, `logo_dark`, `favicon`) are written `/<file>`: the console
 * brings them under the folder's URL. Anything that is not a plain file name (a subfolder, `..`, an
 * absolute URL, `//host/…`) is discarded: the element is missing, the theme stays applied.
 *
 * A URL from another origin is rejected: the image's CSP (`style-src 'self'`, `connect-src 'self'`)
 * would block it anyway, and a theme does not get to decide where the console loads its sheets from.
 *
 * DIRECTION. The console imports the "electric night" direction of graal-night (tinted rules, gradient
 * primary button, mono buttons and labels, aurora rule under the top bar), which is not
 * limited by `data-theme`. A deployment theme that does NOT inherit from graal-night (Diametral inherits from
 * `graal`) does not want it: the console then sets `<html data-direction="plain">`, the switch of
 * @graalsystems/themes 0.2.0 (in the meantime, its local equivalent is in `styles/app.css`).
 * The resolved theme does not say whom it inherits from (`resolve()` removes `extends`); only the header that
 * `graal-theme folder` writes at the top of `theme.css` says it: `/* … theme "x" (extends graal-night) — … *\/`.
 * The console reads it: graal-night (or a theme whose id IS graal-night) keeps the direction, any other
 * parent turns it off, and so does a missing or unreadable header. Limit: the header only names the DIRECT
 * parent; a theme that inherits from a file (`"extends": "./x.json"`) itself a child of graal-night is read
 * as having no direction.
 *
 * LOGO. A theme logo is either a logotype (the name drawn inside, wider than tall), or a plain
 * symbol (Diametral: a square). The theme does not say: the console measures the image before the first render
 * (intrinsic proportions, bounded by the same wait) and, for a symbol, displays the product name next to
 * it. An image that cannot be measured in time is still treated as a logotype, the previous behavior.
 */

/** What the console remembers from an applied deployment theme. */
export type DeploymentTheme = {
  id: string;
  productName: string;
  defaultMode: Mode;
  /** Logo drawn for light mode; if alone, it serves both modes. */
  logo?: string;
  /** Logo drawn for dark mode; if alone, it serves both modes. */
  logoDark?: string;
  favicon?: string;
  /** `night`: the theme inherits from graal-night and keeps its direction; `plain`: `<html data-direction="plain">`. */
  direction: Direction;
  /** `symbol`: a logo without a name, next to which the console writes the product name. */
  logoShape?: LogoShape;
};

export type Direction = 'night' | 'plain';
export type LogoShape = 'symbol' | 'logotype';

export const DEPLOYMENT_THEME_LINK_ID = 'graal-deployment-theme';
/** Maximum wait for `theme.resolved.json` then `theme.css`, like `prefetchHostBrand`. */
export const DEPLOYMENT_THEME_TIMEOUT_MS = 2500;

let applied: DeploymentTheme | undefined;

/** The applied deployment theme, `undefined` as long as there is none (or if it was rejected). */
export const deploymentTheme = (): DeploymentTheme | undefined => applied;

/** Tests only: forgets the applied theme and removes its sheet. */
export function resetDeploymentTheme(): void {
  applied = undefined;
  document.getElementById(DEPLOYMENT_THEME_LINK_ID)?.remove();
  delete document.documentElement.dataset['direction'];
}

/** The theme that carries the "electric night" direction. */
const NIGHT_THEME = 'graal-night';

/**
 * The header of `theme.css` written by @graalsystems/theme:
 * `/* @graalsystems/theme 0.1.0 — theme "x" (extends y) — … *\/`.
 */
const CSS_HEADER_PARENT = /^\/\* @graalsystems\/theme \S+ — theme "[^"]*" \(extends ([^)]+)\) — /u;

/** The parent named by a theme sheet's header, `undefined` if the header names none. */
export function themeCssParent(css: string): string | undefined {
  return CSS_HEADER_PARENT.exec(css.trimStart())?.[1]?.trim();
}

/** A theme's direction: that of the night if it IS graal-night or inherits from it directly. */
export const directionOf = (id: string, parent: string | undefined): Direction =>
  id === NIGHT_THEME || parent === NIGHT_THEME ? 'night' : 'plain';

/** Reads the header of `theme.css`; any error (network, timeout, body already read) yields `undefined`. */
async function readCssParent(href: string, signal: AbortSignal): Promise<string | undefined> {
  try {
    const response = await fetch(href, { signal, cache: 'no-cache' });
    return response.ok ? themeCssParent(await response.text()) : undefined;
  } catch {
    return undefined;
  }
}

/** Beyond this width / height ratio, a logo is a logotype (the name is drawn in it). */
const SYMBOL_MAX_RATIO = 1.5;

/** A symbol (roughly square) or a logotype (wide), from proportions; nothing if they are unknown. */
export function logoShapeOf(width: number, height: number): LogoShape | undefined {
  if (!(width > 0 && height > 0)) return undefined;
  return width / height <= SYMBOL_MAX_RATIO ? 'symbol' : 'logotype';
}

/** What measures a logo (injected by tests: jsdom decodes no image). */
export type LogoProbe = (src: string) => Promise<LogoShape | undefined>;

/**
 * The shape of a logo from its proportions: its intrinsic dimensions, otherwise (an SVG that only has a
 * `viewBox`, depending on the browser) its box placed off screen at a fixed height. `undefined` if the image
 * does not decode.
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

/** `promise`, or `undefined` after `ms`. */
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

/** The folder's URL (origin and path), or `undefined` if it is empty, malformed or from another origin. */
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

/** A plain file name: no separator, no `?`, `#`, `%`, `:`, no control character, no `.` / `..`. */
const PLAIN_FILE_NAME = /^(?!\.{1,2}$)(?!.*\p{Cc})[^/\\?#%:]+$/u;

/**
 * The theme file `/<name>` brought under the folder (`<folder path>/<name>`), or nothing if what
 * remains after the leading `/` is not a plain file name: never an absolute URL, never `..`.
 */
function folderAsset(path: string, value: string | undefined): string | undefined {
  if (value === undefined) return undefined;
  const name = value.startsWith('/') ? value.slice(1) : value;
  return PLAIN_FILE_NAME.test(name) ? `${path}/${encodeURIComponent(name)}` : undefined;
}

/** The folder's path, without origin or trailing `/`: `/theme`. */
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

/** Loads the theme sheet; true if it is ready, false on error or after `timeoutMs`. */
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
 * Reads, validates and applies the deployment theme, BEFORE the first render. Returns the applied theme, or
 * `undefined` (nothing configured, folder missing, unreadable JSON, theme rejected by `validate`, sheet
 * not found, timeout exceeded): the console then keeps its original theme and nothing has been set.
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
    // Dynamic import: the validator (schemas, contrast budget) does not enter the bundle of a
    // console without a deployment theme.
    const { hasErrors, validate } = await import('@graalsystems/theme');
    // A served theme is a RESOLVED theme; a refusal (schema, contrast budget) is never applied.
    if (hasErrors(validate(body))) return undefined;
    const theme = body as ResolvedTheme;
    const files = appliedOf(theme, folderPath(base));
    const remaining = Math.max(0, deadline - Date.now());
    // The sheet, its header (the theme's parent) and the logo's proportions, at the same time.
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
 * True under a deployment theme that does not inherit from graal-night (`<html data-direction="plain">`): the
 * console is "flat", without the accent tints of its own blocks (sidebar).
 */
export const isPlainDirection = (theme: DeploymentTheme | undefined = applied): boolean =>
  theme?.direction === 'plain';

/** The deployment theme's logo for a mode: that of the mode, otherwise the one serving both. */
export function deploymentLogo(mode: Mode, theme: DeploymentTheme | undefined = applied): string | undefined {
  if (!theme) return undefined;
  return mode === 'dark' ? (theme.logoDark ?? theme.logo) : (theme.logo ?? theme.logoDark);
}

/**
 * What the sidebar and the sign-in page display when neither the tenant nor its domain has a
 * brand: the theme's logo alone when it is a logotype (the name is already in it), the logo AND the product name
 * when it is a plain symbol, the product name alone without a logo.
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
 * The sidebar's brand: that of the tenant (white label), the deployment theme behind.
 * The product name (theme with a logo-symbol) is never written next to a tenant's logo.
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
