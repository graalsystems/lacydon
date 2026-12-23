// SPDX-License-Identifier: Apache-2.0
import { apiFetch, type JsonPatchOperation } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * White labeling of a tenant (F9.11, 2026-10-10) — `GET /style` (`findStyleByTenantId`, any
 * member) and `PATCH /style` (`updateStyle`, JSON Patch, `/tenant/admin`). The contract's `Style`
 * schema is a free document (`metadata`); the backend recognizes four keys in it and rejects a
 * malformed value with `400 STYLE_INVALID` that names the field (`TenantManager#problem`):
 *
 * | Key             | Shape                                                   |
 * | --------------- | ------------------------------------------------------- |
 * | `brand_name`    | 1 to 64 characters                                      |
 * | `logo_url`      | `https` URL (compat), or the tenant's uploaded logo (`/api/v1/brand/<id>/logo`) |
 * | `primary_color` | `#RRGGBB`                                               |
 * | `login_theme`   | `graal` or `keycloak` (set on the tenant's realm)       |
 * | `custom_domain` | host name, unique across tenants (redirect allowed by the realm) |
 *
 * The other `metadata` keys (legacy) stay free: the console does not touch them.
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
/** `#RRGGBB` — the same rule as `TenantManager.COLOR`. */
const HEX_COLOR = new RegExp('^#[0-9A-Fa-f]{6}$', 'u');

export const isHexColor = (value: string): boolean => HEX_COLOR.test(value);

/**
 * A DNS host name (F9.11, 2026-10-11): at least two labels, without scheme, port, path or
 * wildcard — the same rule as `TenantManager.DOMAIN` (case is lowercased).
 */
const DOMAIN = new RegExp(
  '^(?=.{4,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]([a-z0-9-]{0,61}[a-z0-9])?$',
  'u',
);
export const isCustomDomain = (value: string): boolean => DOMAIN.test(value.toLowerCase());

/** An absolute `https` URL, without credentials (like the backend). */
export function isLogoUrl(value: string): boolean {
  try {
    const url = new URL(value);
    return url.protocol === 'https:' && url.hostname !== '' && !url.username && !url.password;
  } catch {
    return false;
  }
}

/**
 * The logo is only DISPLAYED if it is served by the console itself: the console's CSP sets
 * `img-src 'self' data: blob:`, an image from another host would be blocked (2026-11-17). An absolute
 * path (`/api/v1/brand/<id>/logo?v=…`, the uploaded logo) or a same-origin URL pass;
 * `//host/…` (same scheme, other host) and everything else are discarded.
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

/** A tenant's uploaded logo (`PUT /style/logo`): the contract's public path, with its digest. */
export const isUploadedLogoPath = (value: string): boolean =>
  /^\/api\/v1\/brand\/[^/?#]+\/logo(\?v=[0-9a-f]{8,64})?$/u.test(value);

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');

/**
 * What the console APPLIES from a style: a malformed value (written before F9.11, or through another
 * route) is ignored rather than applied — an unreadable color or a logo from another host (blocked by
 * the CSP) do not pass.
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

/** `PUT /style/logo`: the body IS the image (PNG or SVG, at most 256 KB); returns the updated style. */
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

/** Read once per tenant and kept: the brand does not change from one page to another. */
export const styleQuery = (tenant: string) =>
  queryOptions({
    queryKey: styleKeys.style(tenant),
    queryFn: ({ signal }) => getStyle(signal),
    staleTime: 5 * 60_000,
    retry: false,
  });

// --- contraste ----------------------------------------------------------------------

/** WCAG 2.x relative luminance of a `#RRGGBB` color. */
export function relativeLuminance(hex: string): number {
  const channel = (offset: number) => {
    const value = Number.parseInt(hex.slice(offset, offset + 2), 16) / 255;
    return value <= 0.04045 ? value / 12.92 : ((value + 0.055) / 1.055) ** 2.4;
  };
  return 0.2126 * channel(1) + 0.7152 * channel(3) + 0.0722 * channel(5);
}

/**
 * Contrast ratio between the primary color and the WHITE text the buttons carry
 * (`--color-signal-foreground`, white in both modes). Below 4.5:1 (WCAG AA), the screen warns.
 */
export const contrastWithWhite = (hex: string): number => 1.05 / (relativeLuminance(hex) + 0.05);
export const MIN_CONTRAST = 4.5;
