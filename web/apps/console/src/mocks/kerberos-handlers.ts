// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { runtimeEnv } from '@/lib/env';
import { managedRefusal } from '@/features/data/warehouses/managed-warehouse';
import { adminDb } from './admin-db';
import { CURRENT_USER, OTHER_USERS, MOCK_PROJECT_ID } from './db';
import { forbiddenFor, sansAdmin } from './sans-admin';

/**
 * Le KDC Kerberos GÉRÉ du locataire (ADR 0114 : KG1, KG2b ; écran KG2e) : `GET|POST|PATCH|DELETE /kerberos/kdc`,
 * `GET me/client-config`, `GET|POST /kerberos/kdc/principals`, `DELETE …/{id}`, `POST …/{id}/rotate`,
 * `GET …/{id}/keytab`, avec les règles du backend (`ManagedKdcManager`) :
 *   - `/tenant/admin` AVANT le corps sur toutes les routes de l'administrateur (`graal.mock.sans-admin` → 403) ;
 *   - `me/client-config` : un humain du realm du locataire (sinon 403), puis pas de KDC 404, image absente 501,
 *     `sso_users` faux 409 `KERBEROS_SSO_USERS_DISABLED` ; LECTURE seule, rien n'est créé ;
 *   - un principal d'UTILISATEUR supprimé est RÉVOQUÉ (il sort de la liste, son nom reste figé) ; la keytab d'un run
 *     ne se télécharge jamais (400) ; un nom de service réservé ou mal formé : 400, un nom pris : 409.
 * Le mock ne connaît pas `POST me/certificate` : la console ne l'appelle jamais (la CLI le fait).
 *
 * `sessionStorage['graal.mock.kerberos']` (absent : `energie-demo` n'a pas de KDC) :
 *   `demo` — KDC prêt, `sso_users` vrai, deux utilisateurs, deux services, un run ;
 *   `empty` — aucun KDC, l'infrastructure privée `kerberos-energie` est là (créer) ;
 *   `sso-off` — KDC prêt, `sso_users` faux ;  `off` — KDC posé mais image absente (501 sur les gestes et `me/*`) ;
 *   `me-forbidden` — `me/client-config` répond 403 (administrateur de la plateforme, jeton machine).
 */
const JSON_HEADERS = { 'Content-Type': 'application/json' };
const ERROR_HEADERS = { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' };
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;
const tenantOf = (request: Request) => request.headers.get('X-Tenant') ?? '';
const problem = (status: number, code: string, message: string, extra: Record<string, unknown> = {}) =>
  HttpResponse.json({ code, message, ...extra }, { status, headers: ERROR_HEADERS });
const featureDisabled = () =>
  problem(501, 'feature_disabled', 'The managed Kerberos KDC is not available on this installation', {
    reason: 'kerberos.kdc',
  });
const noKdc = () => problem(404, 'KERBEROS_KDC_NOT_FOUND', 'The tenant has no managed Kerberos KDC');

type Kdc = {
  id: string;
  realm: string;
  infrastructure_id: string;
  namespace: string;
  state: 'stopped' | 'starting' | 'running' | 'failed' | 'unknown';
  sso_users: boolean;
  created: string;
  /** Lectures restantes avant `running` (un KDC créé démarre : la console relit toutes les 3 s). */
  startingReads: number;
};
type Principal = {
  id: string;
  name: string;
  kind: 'run' | 'service' | 'user';
  kvno: number;
  project_id?: string;
  user_subject?: string;
  retired: boolean;
  created: string;
};
type TenantKerberos = { kdc?: Kdc; principals: Principal[] };

const NOW = '2026-11-09T08:00:00Z';
const daysAgo = (days: number) => new Date(Date.parse(NOW) - days * 86_400_000).toISOString();

let state = new Map<string, TenantKerberos>();
let sequence = 0;

export function resetKerberosDb(): void {
  state = new Map();
  sequence = 0;
}

const mode = () =>
  typeof sessionStorage === 'undefined' ? null : sessionStorage.getItem('graal.mock.kerberos');

/** La graine `demo` d'`energie-demo` : le KDC de l'infrastructure privée `kerberos-energie`. */
export function demoKerberos(ssoUsers = true): TenantKerberos {
  return {
    kdc: {
      id: 'kdc_energie',
      realm: 'ENERGIE-DEMO.GRAAL',
      infrastructure_id: 'inf_kerberos_energie',
      namespace: 'graal-kerberos',
      state: 'running',
      sso_users: ssoUsers,
      created: daysAgo(6),
      startingReads: 0,
    },
    principals: [
      {
        id: 'kp_camille',
        name: 'camille.martin',
        kind: 'user',
        kvno: 1,
        user_subject: CURRENT_USER.remote_user_id ?? '',
        retired: false,
        created: daysAgo(2),
      },
      {
        id: 'kp_yanis',
        name: 'yanis.benali',
        kind: 'user',
        kvno: 1,
        user_subject: OTHER_USERS[0]?.remote_user_id ?? '',
        retired: false,
        created: daysAgo(1),
      },
      {
        id: 'kp_hive',
        name: 'hive/metastore.energie.internal',
        kind: 'service',
        kvno: 2,
        retired: false,
        created: daysAgo(5),
      },
      {
        id: 'kp_http',
        name: 'HTTP/superset.energie.internal',
        kind: 'service',
        kvno: 1,
        retired: false,
        created: daysAgo(4),
      },
      {
        id: 'kp_run',
        name: `run/${MOCK_PROJECT_ID}`,
        kind: 'run',
        kvno: 1,
        project_id: MOCK_PROJECT_ID,
        retired: false,
        created: daysAgo(3),
      },
    ],
  };
}

function of(tenant: string): TenantKerberos {
  let found = state.get(tenant);
  if (!found) {
    const current = mode();
    found =
      tenant === 'energie-demo' && current !== null && current !== 'empty'
        ? demoKerberos(current !== 'sso-off')
        : { principals: [] };
    state.set(tenant, found);
  }
  return found;
}

/**
 * Le KDC géré d'un locataire, pour les realms et identités du lot K2 (`kerberos-k2-handlers.ts`) : la projection
 * de son realm (`managed: true`) et le principal d'une identité `managed`.
 */
export function managedKdcOf(
  tenant: string,
): { id: string; realm: string; address: string; created: string } | undefined {
  const { kdc } = of(tenant);
  return kdc
    ? {
        id: kdc.id,
        realm: kdc.realm,
        address: `graal-kdc.${kdc.namespace}.svc.cluster.local:88`,
        created: kdc.created,
      }
    : undefined;
}

/** Tests : poser l'état Kerberos d'un locataire. */
export function seedKerberos(tenant: string, value: TenantKerberos): void {
  state.set(tenant, structuredClone(value));
}

const unavailable = () => mode() === 'off';

const kdcView = (kdc: Kdc) => {
  if (kdc.state === 'starting') {
    kdc.startingReads -= 1;
    if (kdc.startingReads <= 0) kdc.state = 'running';
  }
  return {
    id: kdc.id,
    realm: kdc.realm,
    infrastructure_id: kdc.infrastructure_id,
    state: kdc.state,
    host: `graal-kdc.${kdc.namespace}.svc.cluster.local`,
    port: 88,
    ...(kdc.sso_users ? { sso_users: true } : {}),
    created: kdc.created,
  };
};

const principalView = (kdc: Kdc, principal: Principal) => ({
  ...(principal.retired ? { retired: true } : {}),
  id: principal.id,
  name: principal.name,
  principal: `${principal.name}@${kdc.realm}`,
  kind: principal.kind,
  ...(principal.project_id ? { project_id: principal.project_id } : {}),
  ...(principal.user_subject ? { user_subject: principal.user_subject } : {}),
  kvno: principal.kvno,
  created: principal.created,
});

const REALM = /^[A-Z0-9][A-Z0-9.-]{0,62}$/u;
const SERVICE = /^(HTTP|[a-z][a-z0-9-]{0,30})\/[a-z0-9][a-z0-9.-]{0,200}$/u;
const RESERVED = ['krbtgt', 'kadmin', 'kiprop', 'K', 'run'];

/**
 * L'autorité PKINIT du realm : un PEM FACTICE (le corps encode une phrase, ce n'est pas un certificat). Le vrai est
 * public de toute façon : c'est l'ancre de tout poste.
 */
const caPem = (realm: string) =>
  [
    '-----BEGIN CERTIFICATE-----',
    btoa(`graal mock - PKINIT authority of ${realm} - not a certificate`),
    '-----END CERTIFICATE-----',
    '',
  ].join('\n');

/** Le `krb5.conf` que rend `KerberosUserSso.krb5Conf` (AES seul, TCP seul, sans DNS, ancre en marqueur). */
const AES = 'aes256-cts-hmac-sha1-96 aes128-cts-hmac-sha1-96';
const krb5Conf = (realm: string, kdc: string) =>
  [
    '# Rendered by graal (managed KDC of the tenant, ADR 0114). Replace @GRAAL_PKINIT_ANCHORS@ by the absolute path of ca_pem.',
    '[libdefaults]',
    `    default_realm = ${realm}`,
    '    dns_lookup_kdc = false',
    '    dns_lookup_realm = false',
    '    dns_canonicalize_hostname = false',
    '    rdns = false',
    '    udp_preference_limit = 1',
    '    allow_weak_crypto = false',
    `    default_tkt_enctypes = ${AES}`,
    `    default_tgs_enctypes = ${AES}`,
    `    permitted_enctypes = ${AES}`,
    '',
    '[realms]',
    `    ${realm} = {`,
    `        kdc = ${kdc}`,
    '        pkinit_anchors = FILE:@GRAAL_PKINIT_ANCHORS@',
    '        pkinit_eku_checking = kpKDC',
    '    }',
    '',
  ].join('\n');

/** Le nom Kerberos de l'utilisateur courant (`KerberosUserSso.normalise`, cas du mock : déjà conforme). */
const callerName = () => (CURRENT_USER.username ?? '').toLowerCase();

async function bodyOf(request: Request): Promise<Record<string, unknown>> {
  try {
    const parsed: unknown = await request.json();
    return typeof parsed === 'object' && parsed !== null ? (parsed as Record<string, unknown>) : {};
  } catch {
    return {};
  }
}

export function kerberosHandlers() {
  return [
    http.get(route('/kerberos/kdc'), ({ request }) => {
      if (sansAdmin()) return forbiddenFor('/tenant/admin');
      const { kdc } = of(tenantOf(request));
      return kdc ? HttpResponse.json(kdcView(kdc), { headers: JSON_HEADERS }) : noKdc();
    }),

    http.post(route('/kerberos/kdc'), async ({ request }) => {
      if (sansAdmin()) return forbiddenFor('/tenant/admin');
      const tenant = tenantOf(request);
      const current = of(tenant);
      // Ordre du serveur (`ManagedKdcManager#createKdc`) : 501, puis le corps, puis 409.
      if (unavailable()) return featureDisabled();
      const body = await bodyOf(request);
      const infrastructureId = body['infrastructure_id'];
      if (typeof infrastructureId !== 'string' || infrastructureId.trim() === '')
        return problem(400, 'MISSING_PARAMETER', 'Missing parameter infrastructure_id');
      const asked = body['realm'];
      if (asked !== undefined && typeof asked !== 'string')
        return problem(400, 'KERBEROS_KDC_INVALID', 'Managed Kerberos KDC invalid: realm');
      const realm =
        asked === undefined || asked.trim() === '' ? `${tenant.toUpperCase()}.GRAAL` : asked.trim();
      if (!REALM.test(realm))
        return problem(
          400,
          'KERBEROS_KDC_INVALID',
          'Managed Kerberos KDC invalid: realm must match ^[A-Z0-9][A-Z0-9.-]{0,62}$',
        );
      if (current.kdc)
        return problem(
          409,
          'KERBEROS_KDC_ALREADY_EXISTS',
          `The tenant already has a managed Kerberos KDC (realm ${current.kdc.realm})`,
        );
      const infrastructure = adminDb.infrastructure(tenant, infrastructureId);
      // Même règle de lieu que les entrepôts gérés ; le namespace des runs n'est connu que du serveur.
      if (
        !infrastructure ||
        managedRefusal(infrastructure) ||
        infrastructure.target?.namespace === 'graal-run'
      )
        return problem(
          400,
          'INFRASTRUCTURE_WORKLOAD_UNSUPPORTED',
          'The managed KDC needs a trusted infrastructure private to the tenant, with a namespace of its own',
        );
      sequence += 1;
      current.kdc = {
        id: `kdc_${tenant.replace(/[^a-z0-9]/gu, '')}_${sequence}`,
        realm,
        infrastructure_id: infrastructureId,
        namespace: infrastructure.target?.namespace ?? 'graal-kerberos',
        state: 'starting',
        sso_users: false,
        created: new Date().toISOString(),
        startingReads: 2,
      };
      current.principals = [];
      return HttpResponse.json(kdcView(current.kdc), { status: 201, headers: JSON_HEADERS });
    }),

    http.patch(route('/kerberos/kdc'), async ({ request }) => {
      if (sansAdmin()) return forbiddenFor('/tenant/admin');
      const current = of(tenantOf(request));
      if (!current.kdc) return noKdc();
      if (unavailable()) return featureDisabled();
      const body = await bodyOf(request);
      const extra = Object.keys(body).filter((key) => key !== 'sso_users');
      if (extra.length > 0)
        return problem(400, 'KERBEROS_KDC_INVALID', `Managed Kerberos KDC invalid: ${extra.join(', ')}`);
      if (typeof body['sso_users'] !== 'boolean')
        return problem(400, 'MISSING_PARAMETER', 'Missing parameter sso_users');
      current.kdc.sso_users = body['sso_users'];
      return HttpResponse.json(kdcView(current.kdc), { headers: JSON_HEADERS });
    }),

    http.delete(route('/kerberos/kdc'), ({ request }) => {
      if (sansAdmin()) return forbiddenFor('/tenant/admin');
      const current = of(tenantOf(request));
      if (!current.kdc) return noKdc();
      current.kdc = undefined;
      current.principals = [];
      return new HttpResponse(null, { status: 204 });
    }),

    http.get(route('/kerberos/kdc/me/client-config'), ({ request }) => {
      // Un humain du realm du locataire — jamais un administrateur de la plateforme ni un jeton machine.
      if (mode() === 'me-forbidden') return forbiddenFor('a human user of the realm of the tenant');
      const { kdc, principals } = of(tenantOf(request));
      if (!kdc) return noKdc();
      if (unavailable()) return featureDisabled();
      if (!kdc.sso_users)
        return problem(
          409,
          'KERBEROS_SSO_USERS_DISABLED',
          'The managed Kerberos KDC of the tenant does not issue tickets to its users (sso_users is false)',
        );
      const frozen = principals.find(
        (principal) => principal.kind === 'user' && principal.user_subject === CURRENT_USER.remote_user_id,
      );
      const address = `graal-kdc.${kdc.namespace}.svc.cluster.local:88`;
      return HttpResponse.json(
        {
          realm: kdc.realm,
          kdc: address,
          ca_pem: caPem(kdc.realm),
          krb5_conf: krb5Conf(kdc.realm, address),
          principal: `${frozen?.name ?? callerName()}@${kdc.realm}`,
        },
        { headers: { ...JSON_HEADERS, 'Cache-Control': 'no-store' } },
      );
    }),

    http.get(route('/kerberos/kdc/principals'), ({ request }) => {
      if (sansAdmin()) return forbiddenFor('/tenant/admin');
      const { kdc, principals } = of(tenantOf(request));
      if (!kdc) return noKdc();
      // KG2c : `include_retired=true` rend AUSSI les membres révoqués (`retired: true`), pour les rétablir.
      const withRetired = new URL(request.url).searchParams.get('include_retired') === 'true';
      return HttpResponse.json(
        principals
          .filter((principal) => withRetired || !principal.retired)
          .sort((a, b) => a.name.localeCompare(b.name))
          .map((principal) => principalView(kdc, principal)),
        { headers: JSON_HEADERS },
      );
    }),

    http.post(route('/kerberos/kdc/principals'), async ({ request }) => {
      if (sansAdmin()) return forbiddenFor('/tenant/admin');
      const current = of(tenantOf(request));
      if (!current.kdc) return noKdc();
      if (unavailable()) return featureDisabled();
      const name = (await bodyOf(request))['name'];
      if (typeof name !== 'string' || name === '')
        return problem(400, 'MISSING_PARAMETER', 'Missing parameter name');
      if (RESERVED.includes(name.split('/', 1)[0] ?? '') || !SERVICE.test(name))
        return problem(400, 'KERBEROS_KDC_INVALID', `Managed Kerberos KDC invalid: name ${name}`);
      if (current.principals.some((principal) => principal.name === name))
        return problem(409, 'KERBEROS_KDC_INVALID', `Managed Kerberos KDC invalid: ${name} exists`);
      sequence += 1;
      const created: Principal = {
        id: `kp_${sequence}`,
        name,
        kind: 'service',
        kvno: 1,
        retired: false,
        created: new Date().toISOString(),
      };
      current.principals.push(created);
      return HttpResponse.json(principalView(current.kdc, created), { status: 201, headers: JSON_HEADERS });
    }),

    http.delete(route('/kerberos/kdc/principals/:principalId'), ({ params, request }) => {
      if (sansAdmin()) return forbiddenFor('/tenant/admin');
      const current = of(tenantOf(request));
      if (!current.kdc) return noKdc();
      if (unavailable()) return featureDisabled();
      const id = String(params['principalId']);
      const found = current.principals.find((principal) => principal.id === id && !principal.retired);
      if (!found)
        return problem(404, 'KERBEROS_PRINCIPAL_NOT_FOUND', `Kerberos principal ${id} doesn't exist`);
      // Un utilisateur est RÉVOQUÉ (gardé, hors liste : son nom ne sera jamais donné à un autre) ; un service, retiré.
      if (found.kind === 'user') found.retired = true;
      else current.principals = current.principals.filter((principal) => principal !== found);
      return new HttpResponse(null, { status: 204 });
    }),

    // KG2c : rétablir un membre révoqué (même principal, même nom), sous le plafond de 500 membres actifs.
    http.post(route('/kerberos/kdc/principals/:principalId/restore'), ({ params, request }) => {
      if (sansAdmin()) return forbiddenFor('/tenant/admin');
      const current = of(tenantOf(request));
      if (!current.kdc) return noKdc();
      if (unavailable()) return featureDisabled();
      const id = String(params['principalId']);
      const found = current.principals.find((principal) => principal.id === id);
      if (!found)
        return problem(404, 'KERBEROS_PRINCIPAL_NOT_FOUND', `Kerberos principal ${id} doesn't exist`);
      if (found.kind !== 'user')
        return problem(
          400,
          'KERBEROS_KDC_INVALID',
          'Managed Kerberos KDC invalid: only a user principal is restored',
        );
      const active = current.principals.filter(
        (principal) => principal.kind === 'user' && !principal.retired,
      );
      if (found.retired && active.length >= 500)
        return problem(409, 'KERBEROS_USER_LIMIT', 'The managed Kerberos KDC serves at most 500 users');
      found.retired = false;
      return HttpResponse.json(principalView(current.kdc, found), { headers: JSON_HEADERS });
    }),

    http.post(route('/kerberos/kdc/principals/:principalId/rotate'), ({ params, request }) => {
      if (sansAdmin()) return forbiddenFor('/tenant/admin');
      const current = of(tenantOf(request));
      if (!current.kdc) return noKdc();
      if (unavailable()) return featureDisabled();
      const id = String(params['principalId']);
      const found = current.principals.find((principal) => principal.id === id && !principal.retired);
      if (!found)
        return problem(404, 'KERBEROS_PRINCIPAL_NOT_FOUND', `Kerberos principal ${id} doesn't exist`);
      found.kvno += 1;
      return HttpResponse.json(principalView(current.kdc, found), { headers: JSON_HEADERS });
    }),

    http.get(route('/kerberos/kdc/principals/:principalId/keytab'), ({ params, request }) => {
      if (sansAdmin()) return forbiddenFor('/tenant/admin');
      const current = of(tenantOf(request));
      if (!current.kdc) return noKdc();
      const id = String(params['principalId']);
      const found = current.principals.find((principal) => principal.id === id && !principal.retired);
      if (!found)
        return problem(404, 'KERBEROS_PRINCIPAL_NOT_FOUND', `Kerberos principal ${id} doesn't exist`);
      if (found.kind !== 'service')
        return problem(400, 'KERBEROS_KDC_INVALID', 'Managed Kerberos KDC invalid: only a service keytab');
      // Une keytab MIT factice : l'octet de version 0x0502, puis rien d'utilisable.
      return new HttpResponse(new Uint8Array([0x05, 0x02, 0x00, 0x00, 0x00, 0x00]), {
        headers: {
          'Content-Type': 'application/octet-stream',
          'Content-Disposition': 'attachment; filename="principal.keytab"',
          'Cache-Control': 'no-store',
        },
      });
    }),
  ];
}
