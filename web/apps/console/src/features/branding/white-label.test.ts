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
 * Marque blanche (F9.11). Les couleurs ci-dessous sont des DONNÉES d'un locataire (`Style.metadata`),
 * pas des couleurs d'interface : elles s'écrivent `#` + chiffres, par `color()`, pour que la règle
 * « tokens uniquement » d'ESLint reste stricte sur tout le reste.
 */
const color = (digits: string) => `#${digits}`;
const TEAL = color('0F766E');
const YELLOW = color('FDE047');

describe('marque blanche — le logo ne s’affiche que s’il est servi par la console (CSP img-src self)', () => {
  it('un logo https d’un autre hôte est écarté, le logo téléversé et la même origine passent', () => {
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

  it('reconnaît le chemin du logo téléversé et rien d’autre', () => {
    expect(isUploadedLogoPath('/api/v1/brand/energie-demo/logo?v=0123456789abcdef')).toBe(true);
    expect(isUploadedLogoPath('/api/v1/brand/energie-demo/logo')).toBe(true);
    expect(isUploadedLogoPath('/api/v1/brand/a/b/logo')).toBe(false);
    expect(isUploadedLogoPath('https://x.test/api/v1/brand/a/logo')).toBe(false);
  });
});

describe('marque blanche — ce que la console applique', () => {
  it('ne garde que les valeurs bien formées (les mêmes règles que TenantManager#problem)', () => {
    expect(
      brandingOf({
        metadata: {
          brand_name: ' Énergie Démo ',
          logo_url: '/api/v1/brand/energie-demo/logo?v=0123456789abcdef',
          primary_color: TEAL,
          login_theme: 'graal',
          autre: 'legacy',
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
          login_theme: 'autre',
        },
      }),
    ).toEqual({ brandName: undefined, logoUrl: undefined, primaryColor: undefined, loginTheme: undefined });
    expect(brandingOf(undefined).brandName).toBeUndefined();
    expect(isLogoUrl('https://user:pw@cdn.test/l.png')).toBe(false);
    expect(isHexColor(color('0f766e'))).toBe(true);
    expect(isHexColor(color('0F76'))).toBe(false);
  });

  it('la couleur principale surcharge le token d’accent sur <html>, et se retire', () => {
    const root = document.createElement('div');
    applyPrimaryColor(TEAL, root);
    expect(root.style.getPropertyValue(BRANDED_TOKEN)).toBe(TEAL);
    applyPrimaryColor(undefined, root);
    expect(root.style.getPropertyValue(BRANDED_TOKEN)).toBe('');
  });

  it('contraste avec le texte blanc des boutons : sombre lisible, jaune pâle refusé', () => {
    expect(contrastWithWhite(TEAL)).toBeGreaterThan(MIN_CONTRAST);
    expect(contrastWithWhite(YELLOW)).toBeLessThan(MIN_CONTRAST);
  });
});

describe('marque blanche — formulaire', () => {
  it('valide avant le réseau : nom ≤ 64, logo https, #RRGGBB, thème connu, domaine sans schéma', () => {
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
      loginTheme: 'autre',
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

  it('JSON Patch : les autres clés de metadata restent, un champ vidé retire sa clé', () => {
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
    // Un style jamais écrit : un seul `add /metadata`.
    expect(toJsonPatch({}, toWhiteLabelPayload({}, { ...whiteLabelValues({}), brandName: 'B' }))).toEqual([
      { op: 'add', path: '/metadata', value: { brand_name: 'B' } },
    ]);
  });

  it('le refus STYLE_INVALID du backend désigne son champ', () => {
    expect(whiteLabelFieldOf('Style invalid: logo_url must be an https URL without credentials')).toBe(
      'logoUrl',
    );
    expect(whiteLabelFieldOf('Style invalid: primary_color must be #RRGGBB')).toBe('primaryColor');
    expect(whiteLabelFieldOf('Style invalid: custom_domain is already used by another tenant')).toBe(
      'customDomain',
    );
    expect(whiteLabelFieldOf('autre chose')).toBeUndefined();
  });
});

describe('marque blanche — mock', () => {
  beforeEach(() => {
    resetStyleDb();
    sessionStorage.removeItem('graal.mock.sans-admin');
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

  it('un style jamais écrit est vide ; un PATCH valide est relu ; un PATCH invalide nomme le champ', async () => {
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

  it('F9.11 : le domaine est ramené en minuscules, unique entre locataires, et résolu publiquement', async () => {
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
        headers: { 'X-Tenant': 'collectivite-nord', 'Content-Type': 'application/json-patch+json' },
        body: JSON.stringify([
          { op: 'add', path: '/metadata', value: { custom_domain: 'console.energie.example' } },
        ]),
      }),
    );
    expect(other!.status).toBe(400);
    expect(await other!.json()).toMatchObject({ code: 'STYLE_INVALID' });
    const unknown = await getResponse(
      styleHandlers(),
      new Request('http://localhost:3000/api/v1/domains/inconnu.example'),
    );
    expect(unknown!.status).toBe(404);
  });

  it('sans /tenant/admin : 403', async () => {
    sessionStorage.setItem('graal.mock.sans-admin', '1');
    expect((await request('PATCH', [{ op: 'add', path: '/metadata', value: {} }])).status).toBe(403);
  });
});
