// SPDX-License-Identifier: Apache-2.0
import { cachedDomain, lookupDomain, type PublicBrand } from '@/auth/realm';
import { deploymentTheme } from './deployment-theme';

/**
 * The token overridden by white labeling: the accent solid (`--g-primary`, the `primary` role of the
 * design system), from which derive `--g-primary-subtle`/`-line`/`-hover`, the console's inherited names
 * (`--color-signal*`, `--color-primary*`, via `@graalsystems/tailwind/compat/lacydon.css`), `bg-primary`, the
 * primary button and the mark. It is a token VALUE set at runtime on `<html>` (inline
 * style, stronger than `[data-mode="light"]`), not a color written in the code: the "tokens
 * only" rule holds. Button text stays `--g-primary-foreground`; `primary-text` (links,
 * focus) is not touched: its contrast on the background is guaranteed by the @graalsystems/theme budget, a
 * tenant color's is not. A deployment theme (`deployment-theme.ts`) is set BEFORE:
 * the tenant's color applies on top.
 */
export const BRANDED_TOKEN = '--g-primary';

/** Sets (or removes) the tenant's primary color on `<html>`. */
export function applyPrimaryColor(color: string | undefined, root: HTMLElement = document.documentElement) {
  if (color) root.style.setProperty(BRANDED_TOKEN, color);
  else root.style.removeProperty(BRANDED_TOKEN);
}

/** The tab title when no brand applies (the one of index.html). */
export const DEFAULT_TITLE = 'graal';
/** Marks the icon set by a brand: the theme (theme-provider) no longer replaces it. */
export const BRAND_ICON_ATTRIBUTE = 'data-brand-icon';

/** The tab title: the brand name, otherwise that of the deployment theme, otherwise "graal". */
export const applyDocumentTitle = (brandName: string | undefined) => {
  document.title = brandName ?? deploymentTheme()?.productName ?? DEFAULT_TITLE;
};

/** The favicon: the brand's logo (same origin), otherwise we leave the theme's. */
export function applyBrandIcon(logoUrl: string | undefined) {
  const link = document.querySelector<HTMLLinkElement>('link[rel="icon"]');
  if (!logoUrl) {
    link?.removeAttribute(BRAND_ICON_ATTRIBUTE);
    return;
  }
  const icon = link ?? Object.assign(document.createElement('link'), { rel: 'icon' });
  icon.removeAttribute('type');
  icon.href = logoUrl;
  icon.setAttribute(BRAND_ICON_ATTRIBUTE, '1');
  if (!link) document.head.append(icon);
}

/** Color, title and favicon of a public brand: before sign-in, from the first render. */
export function applyPublicBrand(brand: PublicBrand | undefined) {
  applyPrimaryColor(brand?.primaryColor);
  applyDocumentTitle(brand?.brandName);
  applyBrandIcon(brand?.logoUrl);
}

/**
 * First render of a console served on a tenant's domain: the public lookup
 * `GET /domains/{host}` returns the brand, applied BEFORE rendering so that the visitor does not see
 * the graal brand flash. Bounded (`timeoutMs`): a slow API does not hold the page, and any
 * failure leaves the graal brand. On an ordinary host (graal, localhost, IP), nothing is sent.
 */
export async function prefetchHostBrand(host: string = window.location.hostname, timeoutMs = 2500) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    const found = await lookupDomain(host, controller.signal);
    if (found?.brand) applyPublicBrand(found.brand);
    return found;
  } catch {
    return undefined;
  } finally {
    clearTimeout(timer);
  }
}

/** The public brand of the current host, read from the cache filled by `prefetchHostBrand`. */
export const hostBrand = (host: string = window.location.hostname): PublicBrand | undefined =>
  cachedDomain(host)?.brand;
