// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { runtimeEnv } from '@/lib/env';
import { applyPatch, db } from './db';
import { forbiddenFor, sansAdmin } from './sans-admin';

/**
 * Marque blanche (F9.11) : `GET /style` (tout membre ; un style jamais écrit rend un `Style` vide,
 * comme `TenantManager#findStyle`) et `PATCH /style` (JSON Patch, `/tenant/admin`), avec les règles
 * de `TenantManager#problem` : 400 `STYLE_INVALID` qui nomme le champ. Un style par locataire.
 */
const MEDIA = (resource: string) => ({ 'Content-Type': `application/vnd.graal.systems.v1.${resource}+json` });
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;
const tenantOf = (request: Request) => request.headers.get('X-Tenant') ?? '';

type MockStyle = { created?: string; updated?: string; metadata?: Record<string, unknown> };
let styles = new Map<string, MockStyle>();

/** Les logos téléversés (`PUT /style/logo`), par locataire : octets, type, empreinte. */
type MockLogo = { type: string; bytes: ArrayBuffer; sha: string };
let logos = new Map<string, MockLogo>();
const LOGO_MAX = 256 * 1024;

export function resetStyleDb(): void {
  styles = new Map();
  logos = new Map();
}

/** Tests : poser le logo téléversé d'un locataire sans passer par `PUT`. */
export function seedLogo(tenant: string, type: string, content: string): void {
  logos.set(tenant, {
    type,
    bytes: new TextEncoder().encode(content).buffer as ArrayBuffer,
    sha: '0123456789abcdef',
  });
}

const logoPath = (tenant: string, sha: string) => `/api/v1/brand/${tenant}/logo?v=${sha}`;

/** Tests : poser le style d'un locataire sans passer par `PATCH`. */
export function seedStyle(tenant: string, style: MockStyle): void {
  styles.set(tenant, structuredClone(style));
}

export const LOGIN_THEMES = ['graal', 'keycloak'];
const HEX = new RegExp('^#[0-9A-Fa-f]{6}$', 'u');
const DOMAIN = new RegExp(
  '^(?=.{4,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]([a-z0-9-]{0,61}[a-z0-9])?$',
  'u',
);
/** Le realm d'un locataire du mock : celui du lookup `?attribute=realm`. */
const realmOf = (tenant: string) => db.tenant(tenant)?.realm ?? `${tenant}-realm`;
const value = (style: MockStyle, key: string) => {
  const raw = style.metadata?.[key];
  return raw === undefined || raw === null || String(raw).trim() === '' ? undefined : String(raw).trim();
};

export function styleProblem(style: MockStyle, tenant?: string): string | undefined {
  const brand = value(style, 'brand_name');
  if (brand && brand.length > 64) return 'brand_name is longer than 64 characters';
  const logo = value(style, 'logo_url');
  const own =
    tenant !== undefined &&
    new RegExp(`^/api/v1/brand/${tenant}/logo(\\?v=[0-9a-f]{8,64})?$`, 'u').test(logo ?? '');
  if (logo && !own) {
    try {
      const url = new URL(logo);
      if (url.protocol !== 'https:' || !url.hostname || url.username || url.password)
        return 'logo_url must be an https URL without credentials';
    } catch {
      return 'logo_url is not a URL';
    }
  }
  const color = value(style, 'primary_color');
  if (color && !HEX.test(color)) return 'primary_color must be #RRGGBB';
  const theme = value(style, 'login_theme');
  if (theme && !LOGIN_THEMES.includes(theme)) return `login_theme must be one of ${LOGIN_THEMES.join(', ')}`;
  const domain = value(style, 'custom_domain');
  if (domain && !DOMAIN.test(domain.toLowerCase()))
    return 'custom_domain must be a DNS host name (no scheme, port, path or wildcard)';
  return undefined;
}

/** `brand` du lookup public : nom, couleur et SEUL le logo téléversé (jamais une URL externe). */
function publicBrand(tenant: string): { brand?: Record<string, string> } {
  const style = styles.get(tenant) ?? {};
  const brand: Record<string, string> = {};
  for (const key of ['brand_name', 'primary_color']) {
    const found = value(style, key);
    if (found) brand[key] = found;
  }
  const logo = value(style, 'logo_url');
  if (logo?.startsWith(`/api/v1/brand/${tenant}/logo`)) brand['logo_url'] = logo;
  return Object.keys(brand).length > 0 ? { brand } : {};
}

const sha16 = async (bytes: ArrayBuffer) =>
  [...new Uint8Array(await crypto.subtle.digest('SHA-256', bytes))]
    .map((b) => b.toString(16).padStart(2, '0'))
    .join('')
    .slice(0, 16);

export function styleHandlers() {
  return [
    // F9.11 (2026-10-11) : public — le locataire derrière un domaine personnalisé.
    http.get(route('/domains/:host'), ({ params }) => {
      const host = String(params['host']).toLowerCase();
      const owner = [...styles.entries()].find(([, style]) => value(style, 'custom_domain') === host)?.[0];
      return owner
        ? HttpResponse.json({ id: owner, realm: realmOf(owner), domain: host, ...publicBrand(owner) })
        : HttpResponse.json(
            { code: 'DOMAIN_NOT_FOUND', message: `No tenant declares domain ${host}` },
            { status: 404, headers: MEDIA('error') },
          );
    }),

    // Logo téléversé : public (même chemin avant et après la connexion), servi tel quel.
    http.get(route('/brand/:tenant/logo'), ({ params }) => {
      const logo = logos.get(String(params['tenant']));
      return logo
        ? new HttpResponse(logo.bytes, {
            headers: { 'Content-Type': logo.type, 'X-Content-Type-Options': 'nosniff' },
          })
        : HttpResponse.json(
            { code: 'LOGO_NOT_FOUND', message: 'No logo' },
            { status: 404, headers: MEDIA('error') },
          );
    }),

    http.put(route('/style/logo'), async ({ request }) => {
      if (sansAdmin()) return forbiddenFor('/tenant/admin');
      const tenant = tenantOf(request);
      const type = (request.headers.get('Content-Type') ?? '').split(';')[0]!.trim();
      if (type !== 'image/png' && type !== 'image/svg+xml') return new HttpResponse(null, { status: 415 });
      const bytes = await request.arrayBuffer();
      if (bytes.byteLength === 0 || bytes.byteLength > LOGO_MAX)
        return HttpResponse.json(
          { code: 'STYLE_INVALID', message: 'Style invalid: the logo must be 1 byte to 256 KiB' },
          { status: 400, headers: MEDIA('error') },
        );
      const sha = await sha16(bytes);
      logos.set(tenant, { type, bytes, sha });
      const current = styles.get(tenant) ?? {};
      const now = new Date().toISOString();
      const saved: MockStyle = {
        ...current,
        metadata: { ...current.metadata, logo_url: logoPath(tenant, sha) },
        created: current.created ?? now,
        updated: now,
      };
      styles.set(tenant, saved);
      return HttpResponse.json(saved, { headers: MEDIA('style') });
    }),

    http.delete(route('/style/logo'), ({ request }) => {
      if (sansAdmin()) return forbiddenFor('/tenant/admin');
      const tenant = tenantOf(request);
      logos.delete(tenant);
      const current = styles.get(tenant) ?? {};
      const metadata = { ...current.metadata };
      if (String(metadata['logo_url'] ?? '').startsWith(`/api/v1/brand/${tenant}/logo`))
        delete metadata['logo_url'];
      const saved: MockStyle = { ...current, metadata, updated: new Date().toISOString() };
      styles.set(tenant, saved);
      return HttpResponse.json(saved, { headers: MEDIA('style') });
    }),

    http.get(route('/style'), ({ request }) =>
      HttpResponse.json(styles.get(tenantOf(request)) ?? {}, { headers: MEDIA('style') }),
    ),

    http.patch(route('/style'), async ({ request }) => {
      if (sansAdmin()) return forbiddenFor('/tenant/admin');
      const tenant = tenantOf(request);
      const next = structuredClone(styles.get(tenant) ?? {}) as Record<string, unknown>;
      for (const operation of (await request.json()) as { op: string; path: string; value?: unknown }[])
        applyPatch(next, operation);
      const metadata = (next as MockStyle).metadata;
      if (metadata && typeof metadata['custom_domain'] === 'string')
        metadata['custom_domain'] = metadata['custom_domain'].trim().toLowerCase();
      const domain = value(next as MockStyle, 'custom_domain');
      const taken =
        domain &&
        [...styles.entries()].some(
          ([other, style]) => other !== tenant && value(style, 'custom_domain') === domain,
        );
      const problem = taken
        ? 'custom_domain is already used by another tenant'
        : styleProblem(next as MockStyle, tenant);
      if (problem)
        return HttpResponse.json(
          { code: 'STYLE_INVALID', message: `Style invalid: ${problem}` },
          { status: 400, headers: MEDIA('error') },
        );
      const now = new Date().toISOString();
      const saved: MockStyle = {
        ...(next as MockStyle),
        created: (next['created'] as string) ?? now,
        updated: now,
      };
      styles.set(tenant, saved);
      return HttpResponse.json(saved, { headers: MEDIA('style') });
    }),
  ];
}
