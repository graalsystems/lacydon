// SPDX-License-Identifier: Apache-2.0
import { cachedDomain, lookupDomain, type PublicBrand } from '@/auth/realm';
import { deploymentTheme } from './deployment-theme';

/**
 * Le token surchargé par la marque blanche : l'aplat d'accent (`--g-primary`, le rôle `primary` du
 * design system), dont dérivent `--g-primary-subtle`/`-line`/`-hover`, les noms hérités de la console
 * (`--color-signal*`, `--color-primary*`, par `@graalsystems/tailwind/compat/lacydon.css`), `bg-primary`, le
 * bouton principal et le sigle. C'est une VALEUR de token posée à l'exécution sur `<html>` (style en
 * ligne, plus fort que `[data-mode="light"]`), pas une couleur écrite dans le code : la règle « tokens
 * uniquement » tient. Le texte des boutons reste `--g-primary-foreground` ; `primary-text` (liens,
 * focus) n'est pas touché : son contraste sur le fond est garanti par le budget de @graalsystems/theme, une
 * couleur de locataire ne l'est pas. Un thème de déploiement (`deployment-theme.ts`) est posé AVANT :
 * la couleur du locataire s'applique par-dessus.
 */
export const BRANDED_TOKEN = '--g-primary';

/** Pose (ou retire) la couleur principale du locataire sur `<html>`. */
export function applyPrimaryColor(color: string | undefined, root: HTMLElement = document.documentElement) {
  if (color) root.style.setProperty(BRANDED_TOKEN, color);
  else root.style.removeProperty(BRANDED_TOKEN);
}

/** Le titre de l'onglet quand aucune marque ne s'applique (celui d'index.html). */
export const DEFAULT_TITLE = 'graal';
/** Marque l'icône posée par une marque : le thème (theme-provider) ne la remplace plus. */
export const BRAND_ICON_ATTRIBUTE = 'data-brand-icon';

/** Le titre de l'onglet : le nom de la marque, sinon celui du thème de déploiement, sinon « graal ». */
export const applyDocumentTitle = (brandName: string | undefined) => {
  document.title = brandName ?? deploymentTheme()?.productName ?? DEFAULT_TITLE;
};

/** Le favicon : le logo de la marque (même origine), sinon on laisse celui du thème. */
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

/** Couleur, titre et favicon d'une marque publique : avant la connexion, dès le premier rendu. */
export function applyPublicBrand(brand: PublicBrand | undefined) {
  applyPrimaryColor(brand?.primaryColor);
  applyDocumentTitle(brand?.brandName);
  applyBrandIcon(brand?.logoUrl);
}

/**
 * Premier rendu d'une console servie sur le domaine d'un locataire : le lookup public
 * `GET /domains/{hôte}` rend la marque, appliquée AVANT le rendu pour que le visiteur ne voie pas
 * la marque graal clignoter. Borné (`timeoutMs`) : une API lente ne retient pas la page, et toute
 * panne laisse la marque graal. Sur un hôte ordinaire (graal, localhost, IP), rien ne part.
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

/** La marque publique de l'hôte courant, lue du cache rempli par `prefetchHostBrand`. */
export const hostBrand = (host: string = window.location.hostname): PublicBrand | undefined =>
  cachedDomain(host)?.brand;
