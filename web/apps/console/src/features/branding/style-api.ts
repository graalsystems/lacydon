// SPDX-License-Identifier: Apache-2.0
import { apiFetch, type JsonPatchOperation } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * Marque blanche d'un locataire (F9.11, 2026-10-10) — `GET /style` (`findStyleByTenantId`, tout
 * membre) et `PATCH /style` (`updateStyle`, JSON Patch, `/tenant/admin`). Le schéma `Style` du
 * contrat est un document libre (`metadata`) ; le backend y reconnaît quatre clés et refuse une
 * valeur mal formée en `400 STYLE_INVALID` qui nomme le champ (`TenantManager#problem`) :
 *
 * | Clé             | Forme                                                   |
 * | --------------- | ------------------------------------------------------- |
 * | `brand_name`    | 1 à 64 caractères                                       |
 * | `logo_url`      | URL `https` (compat), ou le logo téléversé du locataire (`/api/v1/brand/<id>/logo`) |
 * | `primary_color` | `#RRGGBB`                                               |
 * | `login_theme`   | `graal` ou `keycloak` (posé sur le realm du locataire)  |
 * | `custom_domain` | nom d'hôte, unique entre locataires (redirection admise par le realm) |
 *
 * Les autres clés de `metadata` (legacy) restent libres : la console ne les touche pas.
 */
export type ContractStyle = {
  created?: string;
  updated?: string;
  metadata?: Record<string, unknown>;
};

export const LOGIN_THEMES = ['graal', 'keycloak'] as const;
export type LoginTheme = (typeof LOGIN_THEMES)[number];

export type Branding = {
  brandName: string | undefined;
  logoUrl: string | undefined;
  primaryColor: string | undefined;
  loginTheme: LoginTheme | undefined;
};

export const BRAND_NAME_MAX = 64;
/** `#RRGGBB` — la même règle que `TenantManager.COLOR`. */
const HEX_COLOR = new RegExp('^#[0-9A-Fa-f]{6}$', 'u');

export const isHexColor = (value: string): boolean => HEX_COLOR.test(value);

/**
 * Un nom d'hôte DNS (F9.11, 2026-10-11) : au moins deux étiquettes, sans schéma, port, chemin ni
 * joker — la même règle que `TenantManager.DOMAIN` (la casse est ramenée en minuscules).
 */
const DOMAIN = new RegExp(
  '^(?=.{4,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]([a-z0-9-]{0,61}[a-z0-9])?$',
  'u',
);
export const isCustomDomain = (value: string): boolean => DOMAIN.test(value.toLowerCase());

/** Une URL `https` absolue, sans identifiants (comme le backend). */
export function isLogoUrl(value: string): boolean {
  try {
    const url = new URL(value);
    return url.protocol === 'https:' && url.hostname !== '' && !url.username && !url.password;
  } catch {
    return false;
  }
}

/**
 * Le logo n'est AFFICHÉ que s'il est servi par la console elle-même : la CSP de la console fixe
 * `img-src 'self' data: blob:`, une image d'un autre hôte serait bloquée (2026-11-17). Un chemin
 * absolu (`/api/v1/brand/<id>/logo?v=…`, le logo téléversé) ou une URL de la même origine passent ;
 * `//hôte/…` (même schéma, autre hôte) et tout le reste sont écartés.
 */
export function isSameOriginLogo(value: string, origin: string = window.location.origin): boolean {
  if (value.startsWith('//') || value.startsWith('/\\')) return false;
  if (value.startsWith('/')) return true;
  try {
    return new URL(value).origin === origin;
  } catch {
    return false;
  }
}

/** Le logo téléversé d'un locataire (`PUT /style/logo`) : le chemin public du contrat, avec son empreinte. */
export const isUploadedLogoPath = (value: string): boolean =>
  /^\/api\/v1\/brand\/[^/?#]+\/logo(\?v=[0-9a-f]{8,64})?$/u.test(value);

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');

/**
 * Ce que la console APPLIQUE d'un style : une valeur mal formée (écrite avant F9.11, ou par une autre
 * voie) est ignorée plutôt qu'appliquée — une couleur illisible ou un logo d'un autre hôte (bloqué par
 * la CSP) ne passent pas.
 */
export function brandingOf(style: ContractStyle | undefined): Branding {
  const metadata = style?.metadata ?? {};
  const brandName = text(metadata['brand_name']);
  const logoUrl = text(metadata['logo_url']);
  const primaryColor = text(metadata['primary_color']);
  const loginTheme = LOGIN_THEMES.find((theme) => theme === text(metadata['login_theme']));
  return {
    brandName: brandName && brandName.length <= BRAND_NAME_MAX ? brandName : undefined,
    logoUrl: logoUrl && isSameOriginLogo(logoUrl) ? logoUrl : undefined,
    primaryColor: primaryColor && isHexColor(primaryColor) ? primaryColor : undefined,
    loginTheme,
  };
}

export const getStyle = (signal?: AbortSignal) =>
  apiFetch<ContractStyle>({ url: '/style', method: 'GET', resource: 'style', signal });

export const patchStyle = (operations: JsonPatchOperation[]) =>
  apiFetch<ContractStyle>({ url: '/style', method: 'PATCH', data: operations, resource: 'style' });

export const LOGO_MAX_BYTES = 256 * 1024;
export const LOGO_TYPES = ['image/png', 'image/svg+xml'] as const;

/** `PUT /style/logo` : le corps EST l'image (PNG ou SVG, 256 Ko au plus) ; rend le style mis à jour. */
export const putLogo = (file: Blob) =>
  apiFetch<ContractStyle>({
    url: '/style/logo',
    method: 'PUT',
    body: file,
    headers: { 'Content-Type': file.type },
    resource: 'style',
  });

export const deleteLogo = () =>
  apiFetch<ContractStyle>({ url: '/style/logo', method: 'DELETE', resource: 'style' });

export const styleKeys = { style: (tenant: string) => [tenant, 'style'] as const };

/** Lu une fois par locataire et gardé : la marque ne change pas d'une page à l'autre. */
export const styleQuery = (tenant: string) =>
  queryOptions({
    queryKey: styleKeys.style(tenant),
    queryFn: ({ signal }) => getStyle(signal),
    staleTime: 5 * 60_000,
    retry: false,
  });

// --- contraste ----------------------------------------------------------------------

/** Luminance relative WCAG 2.x d'une couleur `#RRGGBB`. */
export function relativeLuminance(hex: string): number {
  const channel = (offset: number) => {
    const value = Number.parseInt(hex.slice(offset, offset + 2), 16) / 255;
    return value <= 0.04045 ? value / 12.92 : ((value + 0.055) / 1.055) ** 2.4;
  };
  return 0.2126 * channel(1) + 0.7152 * channel(3) + 0.0722 * channel(5);
}

/**
 * Rapport de contraste entre la couleur principale et le texte BLANC que portent les boutons
 * (`--color-signal-foreground`, blanc dans les deux modes). Sous 4,5:1 (WCAG AA), l'écran prévient.
 */
export const contrastWithWhite = (hex: string): number => 1.05 / (relativeLuminance(hex) + 0.05);
export const MIN_CONTRAST = 4.5;
