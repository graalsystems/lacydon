// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import { getResponse } from 'msw';
import { beforeEach, describe, expect, it } from 'vitest';
import { resetStyleDb, styleHandlers } from '@/mocks/style-handlers';
import {
  brandingOf,
  contrastWithWhite,
  isHexColor,
  isLogoUrl,
  isSameOriginLogo,
  isUploadedLogoPath,
  MIN_CONTRAST,
} from './style-api';
import { applyPrimaryColor, BRANDED_TOKEN } from './use-branding';
import {
  toWhiteLabelPayload,
  whiteLabelFieldOf,
  whiteLabelSchema,
  whiteLabelValues,
} from './white-label-forms';

/**
 * White labeling (F9.11). The colors below are a tenant's DATA (`Style.metadata`),
 * not interface colors: they are written `#` + digits, through `color()`, so that ESLint's
 * "tokens only" rule stays strict everywhere else.
 */
const color = (digits: string) => `#${digits}`;
const TEAL = color('0F766E');
const YELLOW = color('FDE047');

describe('white label — the logo is shown only if served by the console (CSP img-src self)', () => {
  it('an https logo from another host is discarded, the uploaded logo and same origin pass', () => {
    const logo = (value: string) => brandingOf({ metadata: { logo_url: value } }).logoUrl;
    expect(logo('https://cdn.energie-demo.test/logo.svg')).toBeUndefined();
    expect(logo('//cdn.energie-demo.test/logo.svg')).toBeUndefined();
    expect(logo('/api/v1/brand/energie-demo/logo?v=0123456789abcdef')).toBe(
      '/api/v1/brand/energie-demo/logo?v=0123456789abcdef',
    );
    expect(logo(`${window.location.origin}/api/v1/brand/t/logo`)).toBe(
      `${window.location.origin}/api/v1/brand/t/logo`,
    );
    expect(isSameOriginLogo('https://data.client.com/l.png', 'https://data.client.com')).toBe(true);
    expect(isSameOriginLogo('https://evil.test/l.png', 'https://data.client.com')).toBe(false);
  });

  it('recognizes the path of the uploaded logo and nothing else', () => {
    expect(isUploadedLogoPath('/api/v1/brand/energie-demo/logo?v=0123456789abcdef')).toBe(true);
    expect(isUploadedLogoPath('/api/v1/brand/energie-demo/logo')).toBe(true);
    expect(isUploadedLogoPath('/api/v1/brand/a/b/logo')).toBe(false);
    expect(isUploadedLogoPath('https://x.test/api/v1/brand/a/logo')).toBe(false);
  });
});

describe('white label — what the console applies', () => {
  it('keeps only well-formed values (the same rules as TenantManager#problem)', () => {
    expect(
      brandingOf({
        metadata: {
          brand_name: ' Énergie Démo ',
          logo_url: '/api/v1/brand/energie-demo/logo?v=0123456789abcdef',
          primary_color: TEAL,
          login_theme: 'graal',
          otherValue: 'legacy',
        },
      }),
    ).toEqual({
      brandName: 'Énergie Démo',
      logoUrl: '/api/v1/brand/energie-demo/logo?v=0123456789abcdef',
      primaryColor: TEAL,
      loginTheme: 'graal',
    });
    expect(
      brandingOf({
        metadata: {
          brand_name: 'x'.repeat(65),
          logo_url: 'http://insecure.test/logo.png',
          primary_color: 'teal',
          login_theme: 'other',
        },
      }),
    ).toEqual({ brandName: undefined, logoUrl: undefined, primaryColor: undefined, loginTheme: undefined });
    expect(brandingOf(undefined).brandName).toBeUndefined();
    expect(isLogoUrl('https://user:pw@cdn.test/l.png')).toBe(false);
    expect(isHexColor(color('0f766e'))).toBe(true);
    expect(isHexColor(color('0F76'))).toBe(false);
  });

  it('the primary color overrides the accent token on <html>, and can be removed', () => {
    const root = document.createElement('div');
    applyPrimaryColor(TEAL, root);
    expect(root.style.getPropertyValue(BRANDED_TOKEN)).toBe(TEAL);
    applyPrimaryColor(undefined, root);
    expect(root.style.getPropertyValue(BRANDED_TOKEN)).toBe('');
  });

  it('contrast with the white button text: dark readable, pale yellow refused', () => {
    expect(contrastWithWhite(TEAL)).toBeGreaterThan(MIN_CONTRAST);
    expect(contrastWithWhite(YELLOW)).toBeLessThan(MIN_CONTRAST);
  });
});

describe('white label: form', () => {
  it('validates before the network: name ≤ 64, https logo, #RRGGBB, known theme, domain without scheme', () => {
    const ok = {
      brandName: 'Énergie',
      logoUrl: '',
      primaryColor: TEAL,
      loginTheme: 'keycloak',
      customDomain: 'Console.Energie.example',
    };
    expect(whiteLabelSchema.safeParse(ok).success).toBe(true);
    const issues = whiteLabelSchema.safeParse({
      brandName: 'x'.repeat(65),
      logoUrl: 'ftp://x/l.png',
      primaryColor: 'teal',
      loginTheme: 'other',
      customDomain: 'https://console.energie.example',
    });
    expect(issues.error?.issues.map((issue) => [issue.path[0], issue.message])).toEqual([
      ['brandName', 'tooLong'],
      ['logoUrl', 'invalid'],
      ['primaryColor', 'invalid'],
      ['loginTheme', 'invalid'],
      ['customDomain', 'invalid'],
    ]);
    for (const domain of ['*.energie.example', 'console.energie.example:8443', 'localhost', 'a/b.example'])
      expect(whiteLabelSchema.safeParse({ ...ok, customDomain: domain }).success, domain).toBe(false);
  });

  it('JSON Patch: the other metadata keys stay, an emptied field removes its key', () => {
    const style = {
      updated: '2026-10-10T00:00:00Z',
      metadata: { legacy: 'x', brand_name: 'Ancien', logo_url: 'https://l.test/a.png' },
    };
    const values = { ...whiteLabelValues(style), brandName: 'Nouveau', logoUrl: '', primaryColor: TEAL };
    expect(toJsonPatch(style, toWhiteLabelPayload(style, values))).toEqual([
      { op: 'replace', path: '/metadata/brand_name', value: 'Nouveau' },
      { op: 'remove', path: '/metadata/logo_url' },
      { op: 'add', path: '/metadata/primary_color', value: TEAL },
    ]);
    // A style never written: a single `add /metadata`.
    expect(toJsonPatch({}, toWhiteLabelPayload({}, { ...whiteLabelValues({}), brandName: 'B' }))).toEqual([
      { op: 'add', path: '/metadata', value: { brand_name: 'B' } },
    ]);
  });

  it('the backend STYLE_INVALID refusal designates its field', () => {
    expect(whiteLabelFieldOf('Style invalid: logo_url must be an https URL without credentials')).toBe(
      'logoUrl',
    );
    expect(whiteLabelFieldOf('Style invalid: primary_color must be #RRGGBB')).toBe('primaryColor');
    expect(whiteLabelFieldOf('Style invalid: custom_domain is already used by another tenant')).toBe(
      'customDomain',
    );
    expect(whiteLabelFieldOf('other chose')).toBeUndefined();
  });
});

describe('white label: mock', () => {
  beforeEach(() => {
    resetStyleDb();
    sessionStorage.removeItem('graal.mock.no-admin');
  });
  const request = async (method: 'GET' | 'PATCH', body?: unknown) => {
    const response = await getResponse(
      styleHandlers(),
      new Request('http://localhost:3000/api/v1/style', {
        method,
        headers: { 'X-Tenant': 'energie-demo', 'Content-Type': 'application/json-patch+json' },
        ...(body ? { body: JSON.stringify(body) } : {}),
      }),
    );
    return { status: response!.status, body: (await response!.json()) as Record<string, unknown> };
  };

  it('a style never written is empty; a valid PATCH is read back; an invalid PATCH names the field', async () => {
    expect((await request('GET')).body).toEqual({});
    const saved = await request('PATCH', [
      { op: 'add', path: '/metadata', value: { brand_name: 'Énergie', primary_color: TEAL } },
    ]);
    expect(saved.status).toBe(200);
    expect((await request('GET')).body['metadata']).toEqual({ brand_name: 'Énergie', primary_color: TEAL });
    const refused = await request('PATCH', [
      { op: 'replace', path: '/metadata/primary_color', value: 'teal' },
    ]);
    expect(refused.status).toBe(400);
    expect(refused.body).toMatchObject({
      code: 'STYLE_INVALID',
      message: 'Style invalid: primary_color must be #RRGGBB',
    });
  });

  it('F9.11: the domain is lowercased, unique across tenants, and resolved publicly', async () => {
    const saved = await request('PATCH', [
      { op: 'add', path: '/metadata', value: { custom_domain: 'Console.Energie.example' } },
    ]);
    expect(saved.status).toBe(200);
    expect((saved.body['metadata'] as Record<string, unknown>)['custom_domain']).toBe(
      'console.energie.example',
    );
    const lookup = await getResponse(
      styleHandlers(),
      new Request('http://localhost:3000/api/v1/domains/console.energie.example'),
    );
    expect(lookup!.status).toBe(200);
    expect(await lookup!.json()).toMatchObject({ id: 'energie-demo', domain: 'console.energie.example' });
    const other = await getResponse(
      styleHandlers(),
      new Request('http://localhost:3000/api/v1/style', {
        method: 'PATCH',
        headers: { 'X-Tenant': 'northern-council', 'Content-Type': 'application/json-patch+json' },
        body: JSON.stringify([
          { op: 'add', path: '/metadata', value: { custom_domain: 'console.energie.example' } },
        ]),
      }),
    );
    expect(other!.status).toBe(400);
    expect(await other!.json()).toMatchObject({ code: 'STYLE_INVALID' });
    const unknown = await getResponse(
      styleHandlers(),
      new Request('http://localhost:3000/api/v1/domains/unknown.example'),
    );
    expect(unknown!.status).toBe(404);
  });

  it('without /tenant/admin: 403', async () => {
    sessionStorage.setItem('graal.mock.no-admin', '1');
    expect((await request('PATCH', [{ op: 'add', path: '/metadata', value: {} }])).status).toBe(403);
  });
});
