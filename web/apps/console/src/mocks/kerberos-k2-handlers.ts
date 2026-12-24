// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { runtimeEnv } from '@/lib/env';
import { accessDb } from './access-db';
import { applyPatch, CURRENT_USER, db, MOCK_PROJECT_ID } from './db';
import { managedKdcOf } from './kerberos-handlers';
import { fromNow, k2Mode } from './kerberos-k2-mode';
import { connectionDb } from './l07-db';
import { forbiddenFor, withoutAdmin } from './no-admin';

/**
 * The tenant's Kerberos realms and the Kerberos identities of a project (ADR 0114, lot K2; PR 4 of the K2/K3 plan,
 * console): the ten operations of the contract (`/kerberos/realms`, `/projects/{projectId}/kerberos-identities`),
 * with the rules of the plan (the real backend arrives with PR 2):
 *   - realms: `/tenant/admin` to write (`graal.mock.no-admin` → 403 before the body); name in uppercase,
 *     never GRAAL, *.GRAAL nor the realm of the managed KDC (409); 1 to 5 KDCs; AES only; durations ≥ 300 s; name
 *     immutable; the realm of the managed KDC is a read-only PROJECTION (400 on write); an identity that points to
 *     it: 409 `KERBEROS_REALM_IN_USE`;
 *   - identities: name unique within the project (409); keytab / password: a declared realm, a principal of that
 *     realm, a project secret carrying ITS label; `cluster-secret` (lot K3, served since #954): 201, or the explicit
 *     400s of `KerberosClusterSecrets` and the 403 `/infrastructure/edit` (`clusterSecretProblem`); `managed`: a
 *     managed KDC (400 otherwise); a connection that
 *     points to it: 409 `KERBEROS_IDENTITY_IN_USE`.
 * Scenarios: `kerberos-k2-mode.ts` (`graal.mock.kerberos-k2`).
 */
const VND_REALM = { 'Content-Type': 'application/vnd.graal.systems.v1.kerberos-realm+json' };
const VND_IDENTITY = { 'Content-Type': 'application/vnd.graal.systems.v1.kerberos-identity+json' };
const ERROR_HEADERS = { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' };
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;
const tenantOf = (request: Request) => request.headers.get('X-Tenant') ?? '';
const problem = (status: number, code: string, message: string, extra: Record<string, unknown> = {}) =>
  HttpResponse.json({ code, message, ...extra }, { status, headers: ERROR_HEADERS });
const disabled = (reason: string) =>
  problem(501, 'feature_disabled', `This feature is not available on this installation (${reason})`, {
    reason,
  });

const AES = [
  'aes256-cts-hmac-sha1-96',
  'aes128-cts-hmac-sha1-96',
  'aes256-cts-hmac-sha384-192',
  'aes128-cts-hmac-sha256-128',
];
const REALM_NAME = /^[A-Z0-9](?:[A-Z0-9._-]{0,252}[A-Z0-9])?$/u;
const HOST_PORT = /^[A-Za-z0-9][A-Za-z0-9.-]{0,252}(?::\d{1,5})?$/u;
const DOMAIN = /^\.?[A-Za-z0-9][A-Za-z0-9.-]{0,252}$/u;
const PRINCIPAL = /^[A-Za-z0-9._-]{1,64}(\/[A-Za-z0-9._-]{1,253})?@[A-Za-z0-9.-]{1,253}$/u;
const IDENTITY_NAME = /^[a-z0-9][a-z0-9_-]{0,62}$/u;
const REALM_FIELDS = [
  'name',
  'kdcs',
  'enctypes',
  'domain_realm',
  'capaths',
  'ticket_lifetime',
  'renew_lifetime',
  'description',
];
const IDENTITY_FIELDS = [
  'name',
  'principal',
  'realm_id',
  'source',
  'secret_id',
  'infrastructure_id',
  'secret_name',
  'secret_key',
  'content',
  'kvno',
  'expires_at',
];

type Realm = {
  id: string;
  name: string;
  kdcs: string[];
  enctypes?: string[];
  domain_realm?: string[];
  capaths?: Record<string, string>;
  ticket_lifetime?: number;
  renew_lifetime?: number;
  description?: string;
  owner: string;
  created: string;
  updated: string;
};
type Identity = {
  id: string;
  project_id: string;
  name: string;
  principal?: string;
  realm_id?: string;
  source: 'keytab' | 'password' | 'cluster-secret' | 'managed';
  secret_id?: string;
  infrastructure_id?: string;
  secret_name?: string;
  secret_key?: string;
  content?: 'keytab' | 'delegation-token';
  kvno?: number;
  enctypes_observed?: string[];
  kvno_observed_at?: string;
  expires_at?: string;
  owner: string;
  created: string;
  updated: string;
};
type TenantK2 = { realms: Realm[]; identities: Identity[] };

const OWNER = `${CURRENT_USER.firstname} ${CURRENT_USER.lastname}`;
let state = new Map<string, TenantK2>();
let sequence = 0;

export function resetKerberosK2Db(): void {
  state = new Map();
  sequence = 0;
}

/** The `demo` seed of `energie-demo`: an AD and an MIT KDC, three identities of `prj_conso`. */
export function demoK2(): TenantK2 {
  return {
    realms: [
      {
        id: 'rlm_ad',
        name: 'AD.ENERGIE.FR',
        kdcs: ['dc1.ad.energie.fr', 'dc2.ad.energie.fr:88'],
        enctypes: ['aes256-cts-hmac-sha1-96', 'aes128-cts-hmac-sha1-96'],
        domain_realm: ['.ad.energie.fr', 'namenode.lac.internal'],
        capaths: { 'ENERGIE-DEMO.GRAAL': '.' },
        ticket_lifetime: 36_000,
        renew_lifetime: 604_800,
        description: 'Active Directory directory of the management.',
        owner: OWNER,
        created: fromNow(-30),
        updated: fromNow(-12),
      },
      {
        id: 'rlm_lac',
        name: 'LAC.INTERNAL',
        kdcs: ['kdc1.lac.internal'],
        domain_realm: ['.lac.internal'],
        description: 'MIT KDC of the historical Hadoop lake.',
        owner: OWNER,
        created: fromNow(-60),
        updated: fromNow(-60),
      },
    ],
    identities: [
      {
        id: 'kid_svc_graal',
        project_id: MOCK_PROJECT_ID,
        name: 'svc-graal',
        principal: 'svc-graal@AD.ENERGIE.FR',
        realm_id: 'rlm_ad',
        source: 'keytab',
        secret_id: 'krb-svc-graal-keytab',
        kvno: 4,
        enctypes_observed: ['aes256-cts-hmac-sha1-96', 'aes128-cts-hmac-sha1-96'],
        kvno_observed_at: fromNow(-1),
        expires_at: fromNow(10),
        owner: OWNER,
        created: fromNow(-9),
        updated: fromNow(-1),
      },
      {
        id: 'kid_svc_batch',
        project_id: MOCK_PROJECT_ID,
        name: 'svc-batch',
        principal: 'svc-batch@AD.ENERGIE.FR',
        realm_id: 'rlm_ad',
        source: 'password',
        secret_id: 'krb-svc-batch-password',
        expires_at: fromNow(-3),
        owner: OWNER,
        created: fromNow(-40),
        updated: fromNow(-40),
      },
      {
        id: 'kid_lac_ingest',
        project_id: MOCK_PROJECT_ID,
        name: 'lac-ingest',
        principal: 'ingest/etl.lac.internal@LAC.INTERNAL',
        realm_id: 'rlm_lac',
        source: 'keytab',
        secret_id: 'krb-lac-keytab',
        kvno: 2,
        enctypes_observed: ['aes256-cts-hmac-sha1-96'],
        kvno_observed_at: fromNow(-5),
        expires_at: fromNow(200),
        owner: OWNER,
        created: fromNow(-60),
        updated: fromNow(-5),
      },
    ],
  };
}

function of(tenant: string): TenantK2 {
  let found = state.get(tenant);
  if (!found) {
    const mode = k2Mode();
    found =
      tenant === 'energie-demo' && (mode === 'demo' || mode === 'identities-forbidden')
        ? demoK2()
        : { realms: [], identities: [] };
    state.set(tenant, found);
  }
  return found;
}

/** Tests: set the realms and identities of a tenant. */
export function seedKerberosK2(tenant: string, value: TenantK2): void {
  state.set(tenant, structuredClone(value));
}

const off = () => k2Mode() === 'off';
const identitiesForbidden = () => k2Mode() === 'identities-forbidden';

/** The realm of the managed KDC, PROJECTED (read-only): the KDC id, its address. */
function managedProjection(tenant: string) {
  const kdc = managedKdcOf(tenant);
  return kdc
    ? { id: kdc.id, name: kdc.realm, kdcs: [kdc.address], managed: true, created: kdc.created }
    : undefined;
}

async function bodyOf(request: Request): Promise<unknown> {
  try {
    return (await request.json()) as unknown;
  } catch {
    return undefined;
  }
}
const isRecord = (value: unknown): value is Record<string, unknown> =>
  typeof value === 'object' && value !== null && !Array.isArray(value);

/** `KerberosRealmManager#validate` (plan K2 §1.1), reduced to the mock: the reason for refusal, or nothing. */
function realmProblem(realm: Record<string, unknown>): string | undefined {
  const unknown = Object.keys(realm).filter((key) => !REALM_FIELDS.includes(key));
  if (unknown.length > 0) return `unknown field ${unknown.join(', ')}`;
  const name = realm['name'];
  if (typeof name !== 'string' || !REALM_NAME.test(name)) return 'name must be DNS labels in upper case';
  if (name === 'GRAAL' || name.endsWith('.GRAAL')) return 'GRAAL and *.GRAAL are reserved';
  const kdcs = realm['kdcs'];
  if (!Array.isArray(kdcs) || kdcs.length < 1 || kdcs.length > 5) return 'kdcs: 1 to 5';
  if (kdcs.some((kdc) => typeof kdc !== 'string' || !HOST_PORT.test(kdc))) return 'kdcs: host[:port]';
  const enctypes = realm['enctypes'];
  if (enctypes !== undefined && (!Array.isArray(enctypes) || enctypes.some((e) => !AES.includes(String(e)))))
    return 'enctypes: AES only';
  const domains = realm['domain_realm'];
  if (
    domains !== undefined &&
    (!Array.isArray(domains) || domains.some((d) => typeof d !== 'string' || !DOMAIN.test(d)))
  )
    return 'domain_realm: host or .suffix';
  const capaths = realm['capaths'];
  if (
    capaths !== undefined &&
    (!isRecord(capaths) ||
      Object.entries(capaths).some(
        ([target, via]) =>
          !REALM_NAME.test(target) || typeof via !== 'string' || (via !== '.' && !REALM_NAME.test(via)),
      ))
  )
    return 'capaths: REALM = REALM or .';
  for (const key of ['ticket_lifetime', 'renew_lifetime']) {
    const value = realm[key];
    if (value !== undefined && (typeof value !== 'number' || !Number.isInteger(value) || value < 300))
      return `${key}: 300 seconds at least`;
  }
  return undefined;
}

const realmInvalid = (reason: string) =>
  problem(400, 'KERBEROS_REALM_INVALID', `Kerberos realm invalid: ${reason}`);
const realmNotFound = (id: string) =>
  problem(404, 'KERBEROS_REALM_NOT_FOUND', `Kerberos realm ${id} doesn't exist`);
const identityInvalid = (reason: string) =>
  problem(400, 'KERBEROS_IDENTITY_INVALID', `Kerberos identity invalid: ${reason}`);
const identityNotFound = (id: string) =>
  problem(404, 'KERBEROS_IDENTITY_NOT_FOUND', `Kerberos identity ${id} doesn't exist`);

const realmView = (realm: Realm) => structuredClone(realm);
const identityView = (identity: Identity) => structuredClone(identity);

/** The namespace of the platform runs (`graal.run.namespace`): never that of an identity's Secret. */
const RUN_NAMESPACE = 'graal-run';
const SECRET_NAME = /^[a-z0-9]([-a-z0-9]*[a-z0-9])?(\.[a-z0-9]([-a-z0-9]*[a-z0-9])?)*$/u;
const SECRET_KEY = /^[-._a-zA-Z0-9]{1,253}$/u;
const RESERVED_SECRET =
  /[0-9a-f]{40}|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|(-run-credentials|-pull|-s3|\.credentials\.postgresql\.acid\.zalan\.do)$/u;

/**
 * Lot K3 (served since #954): `KerberosIdentityManager#clusterSecret` and `KerberosClusterSecrets` reduced to the
 * mock, SAME texts as the server (the console reads them, `identity-refusals.ts`): shape, then the
 * `/infrastructure/edit` permission (a namespace ending in `-read` refuses it), then the realm and location.
 * Nothing is read: the kvno stays DECLARED.
 */
function clusterSecretProblem(tenant: string, identity: Record<string, unknown>): Response | undefined {
  if (identity['secret_id'] !== undefined)
    return identityInvalid(
      'source cluster-secret takes no secret_id: the keytab or the tokens stay in a Secret of the namespace of the infrastructure, that graal never reads',
    );
  const principal = identity['principal'];
  if (typeof principal !== 'string' || !PRINCIPAL.test(principal))
    return identityInvalid('principal is required for source cluster-secret: name[/instance]@REALM');
  if (typeof identity['realm_id'] !== 'string')
    return identityInvalid('realm_id is required for source cluster-secret (GET /kerberos/realms)');
  const infrastructureId = identity['infrastructure_id'];
  if (typeof infrastructureId !== 'string')
    return identityInvalid(
      'infrastructure_id is required for source cluster-secret: the infrastructure whose namespace holds the Secret (its runs only use the identity)',
    );
  const name = identity['secret_name'];
  if (typeof name !== 'string' || name.trim() === '')
    return identityInvalid(
      'secret_name is required for source cluster-secret: the name of a Secret of the namespace of the infrastructure',
    );
  if (name.length > 253 || !SECRET_NAME.test(name))
    return identityInvalid(
      'secret_name must be the name of a Kubernetes Secret (lower case DNS-1123 subdomain, 253 characters at most)',
    );
  if (RESERVED_SECRET.test(name))
    return identityInvalid(
      'secret_name names a Secret that graal creates (run, pull, managed warehouse, KDC or store): a Kerberos identity designates a Secret of the client only',
    );
  const key = identity['secret_key'];
  if (typeof key !== 'string' || key.trim() === '')
    return identityInvalid(
      'secret_key is required for source cluster-secret: the key of the Secret that holds the keytab or the tokens',
    );
  if (!SECRET_KEY.test(key) || key === '.' || key === '..')
    return identityInvalid(
      'secret_key must be the key of a Kubernetes Secret ([-._a-zA-Z0-9], 253 characters at most)',
    );
  const content = identity['content'] ?? 'keytab';
  if (content !== 'keytab' && content !== 'delegation-token')
    return identityInvalid('content must be keytab or delegation-token');
  const kvno = identity['kvno'];
  if (kvno !== undefined && !(typeof kvno === 'number' && Number.isInteger(kvno) && kvno >= 0))
    return identityInvalid('kvno must be a positive integer (declared: graal never reads the keytab)');
  const infrastructure = db.infrastructures(tenant).find((candidate) => candidate.id === infrastructureId);
  const namespace = infrastructure?.target?.namespace?.trim() ?? '';
  if (namespace.endsWith('-read'))
    return forbiddenFor(`/infrastructure/edit on infrastructure ${infrastructureId}`);
  const realm = of(tenant).realms.find((candidate) => candidate.id === identity['realm_id']);
  if (!realm)
    return managedKdcOf(tenant)?.id === identity['realm_id']
      ? identityInvalid('realm_id designates the realm of the managed KDC: use the source managed')
      : identityInvalid('realm_id is not a realm of the tenant (GET /kerberos/realms)');
  if (!principal.endsWith(`@${realm.name}`))
    return identityInvalid(`principal must be in the realm of realm_id (@${realm.name})`);
  if (!infrastructure) return identityInvalid('infrastructure_id is not an infrastructure of the tenant');
  if ((infrastructure.target?.type ?? '') !== 'kubernetes')
    return identityInvalid(`infrastructure ${infrastructureId} is not a Kubernetes cluster`);
  if (infrastructure.type !== 'private')
    return identityInvalid(
      `infrastructure ${infrastructureId} is shared between tenants: the Secret of a Kerberos identity lives in a namespace of an infrastructure PRIVATE to the tenant`,
    );
  if (namespace === '')
    return identityInvalid(
      `infrastructure ${infrastructureId} has no namespace of its own: the Secret of a Kerberos identity never lives in the run namespace of the platform`,
    );
  if (namespace === RUN_NAMESPACE)
    return identityInvalid(
      `namespace ${namespace} of infrastructure ${infrastructureId} is the run namespace of the platform`,
    );
  return undefined;
}

/** `KerberosIdentityManager#validate` reduced to the mock: explicit 400 (403 `/infrastructure/edit`), or nothing. */
function identityProblem(
  tenant: string,
  projectId: string,
  identity: Record<string, unknown>,
): Response | undefined {
  const unknown = Object.keys(identity).filter((key) => !IDENTITY_FIELDS.includes(key));
  if (unknown.length > 0) return identityInvalid(`unknown field ${unknown.join(', ')}`);
  const name = identity['name'];
  if (typeof name !== 'string' || !IDENTITY_NAME.test(name)) return identityInvalid('name');
  const source = identity['source'];
  if (source === 'cluster-secret') return clusterSecretProblem(tenant, identity);
  if (source === 'managed') {
    if (!managedKdcOf(tenant)) return identityInvalid('the tenant has no managed KDC');
    return undefined;
  }
  if (source !== 'keytab' && source !== 'password') return identityInvalid('source');
  const realm = of(tenant).realms.find((candidate) => candidate.id === identity['realm_id']);
  if (!realm) return identityInvalid('realm_id is not a realm of the tenant');
  const principal = identity['principal'];
  if (typeof principal !== 'string' || !PRINCIPAL.test(principal)) return identityInvalid('principal');
  if (!principal.endsWith(`@${realm.name}`))
    return identityInvalid(`principal is not of realm ${realm.name}`);
  const secretId = identity['secret_id'];
  const secret = typeof secretId === 'string' ? accessDb.secret(secretId) : undefined;
  const label = source === 'keytab' ? 'graal.systems/kerberos-keytab' : 'graal.systems/kerberos-password';
  if (!secret || secret.labels?.['graal.systems/project'] !== projectId || secret.labels?.[label] !== 'true')
    return identityInvalid(`secret_id is not a secret of the project labelled ${label}=true`);
  return undefined;
}

export function kerberosK2Handlers() {
  const identities = '/projects/:projectId/kerberos-identities';
  return [
    // --- realms ---------------------------------------------------------------------------------------------------
    http.get(route('/kerberos/realms'), ({ request }) => {
      if (off()) return disabled('kerberos.realms');
      const tenant = tenantOf(request);
      const managed = managedProjection(tenant);
      return HttpResponse.json([...of(tenant).realms.map(realmView), ...(managed ? [managed] : [])], {
        headers: VND_REALM,
      });
    }),

    http.post(route('/kerberos/realms'), async ({ request }) => {
      if (withoutAdmin()) return forbiddenFor('/tenant/admin');
      if (off()) return disabled('kerberos.realms');
      const tenant = tenantOf(request);
      const body = await bodyOf(request);
      if (!isRecord(body)) return problem(400, 'MISSING_PARAMETER', 'Missing body');
      const reason = realmProblem(body);
      if (reason) return realmInvalid(reason);
      const name = String(body['name']);
      const current = of(tenant);
      if (current.realms.some((realm) => realm.name === name) || managedKdcOf(tenant)?.realm === name)
        return problem(409, 'KERBEROS_REALM_ALREADY_EXISTS', `The tenant already declares the realm ${name}`);
      sequence += 1;
      const now = new Date().toISOString();
      const created: Realm = {
        ...(body as Omit<Realm, 'id' | 'owner' | 'created' | 'updated'>),
        id: `rlm_${sequence}`,
        owner: OWNER,
        created: now,
        updated: now,
      };
      current.realms.push(created);
      return HttpResponse.json(realmView(created), {
        status: 201,
        headers: { ...VND_REALM, Location: `/kerberos/realms/${created.id}` },
      });
    }),

    http.get(route('/kerberos/realms/:realmId'), ({ params, request }) => {
      if (off()) return disabled('kerberos.realms');
      const tenant = tenantOf(request);
      const id = String(params['realmId']);
      const managed = managedProjection(tenant);
      if (managed?.id === id) return HttpResponse.json(managed, { headers: VND_REALM });
      const realm = of(tenant).realms.find((candidate) => candidate.id === id);
      return realm ? HttpResponse.json(realmView(realm), { headers: VND_REALM }) : realmNotFound(id);
    }),

    http.patch(route('/kerberos/realms/:realmId'), async ({ params, request }) => {
      if (withoutAdmin()) return forbiddenFor('/tenant/admin');
      if (off()) return disabled('kerberos.realms');
      const tenant = tenantOf(request);
      const id = String(params['realmId']);
      if (managedProjection(tenant)?.id === id)
        return realmInvalid('the realm of the managed KDC is read-only');
      const realm = of(tenant).realms.find((candidate) => candidate.id === id);
      if (!realm) return realmNotFound(id);
      const operations = await bodyOf(request);
      if (!Array.isArray(operations)) return realmInvalid('a JSON Patch is expected');
      const draft = structuredClone(realm) as unknown as Record<string, unknown>;
      for (const operation of operations as { op: string; path: string; value?: unknown }[])
        applyPatch(draft, operation);
      if (draft['name'] !== realm.name) return realmInvalid('the name never changes');
      const { id: _id, owner: _owner, created: _created, updated: _updated, ...fields } = draft;
      const reason = realmProblem(fields);
      if (reason) return realmInvalid(reason);
      Object.assign(realm, draft, { updated: new Date().toISOString() });
      for (const key of REALM_FIELDS) if (!(key in draft)) delete (realm as Record<string, unknown>)[key];
      return HttpResponse.json(realmView(realm), { headers: VND_REALM });
    }),

    http.delete(route('/kerberos/realms/:realmId'), ({ params, request }) => {
      if (withoutAdmin()) return forbiddenFor('/tenant/admin');
      if (off()) return disabled('kerberos.realms');
      const tenant = tenantOf(request);
      const id = String(params['realmId']);
      if (managedProjection(tenant)?.id === id)
        return realmInvalid('the realm of the managed KDC is read-only');
      const current = of(tenant);
      const realm = current.realms.find((candidate) => candidate.id === id);
      if (!realm) return realmNotFound(id);
      if (current.identities.some((identity) => identity.realm_id === id))
        return problem(409, 'KERBEROS_REALM_IN_USE', `An identity designates the realm ${realm.name}`);
      current.realms = current.realms.filter((candidate) => candidate !== realm);
      return new HttpResponse(null, { status: 204 });
    }),

    // --- identities of a project -----------------------------------------------------------------------------
    http.get(route(identities), ({ params, request }) => {
      if (identitiesForbidden()) return forbiddenFor('/project/read');
      if (off()) return disabled('kerberos.identities');
      const projectId = String(params['projectId']);
      if (!db.project(projectId))
        return problem(404, 'PROJECT_NOT_FOUND', `Project ${projectId} doesn't exist`);
      return HttpResponse.json(
        of(tenantOf(request))
          .identities.filter((identity) => identity.project_id === projectId)
          .map(identityView),
        { headers: VND_IDENTITY },
      );
    }),

    http.post(route(identities), async ({ params, request }) => {
      if (identitiesForbidden() || withoutAdmin()) return forbiddenFor('/project/edit');
      if (off()) return disabled('kerberos.identities');
      const projectId = String(params['projectId']);
      if (!db.project(projectId))
        return problem(404, 'PROJECT_NOT_FOUND', `Project ${projectId} doesn't exist`);
      const tenant = tenantOf(request);
      const body = await bodyOf(request);
      if (!isRecord(body)) return problem(400, 'MISSING_PARAMETER', 'Missing body');
      const refused = identityProblem(tenant, projectId, body);
      if (refused) return refused;
      const current = of(tenant);
      if (
        current.identities.some(
          (identity) => identity.project_id === projectId && identity.name === body['name'],
        )
      )
        return problem(
          409,
          'KERBEROS_IDENTITY_ALREADY_EXISTS',
          `The project already has the identity ${String(body['name'])}`,
        );
      sequence += 1;
      const now = new Date().toISOString();
      const managed = body['source'] === 'managed' ? managedKdcOf(tenant) : undefined;
      const created: Identity = {
        ...(body as Omit<Identity, 'id' | 'project_id' | 'owner' | 'created' | 'updated'>),
        id: `kid_${sequence}`,
        project_id: projectId,
        ...(managed ? { principal: `run/${projectId}@${managed.realm}`, kvno: 1 } : {}),
        // A keytab is READ on write: its kvno and encryption types are observed.
        ...(body['source'] === 'keytab'
          ? {
              kvno: 1,
              enctypes_observed: ['aes256-cts-hmac-sha1-96', 'aes128-cts-hmac-sha1-96'],
              kvno_observed_at: now,
            }
          : {}),
        owner: OWNER,
        created: now,
        updated: now,
      };
      current.identities.push(created);
      return HttpResponse.json(identityView(created), {
        status: 201,
        headers: { ...VND_IDENTITY, Location: `/projects/${projectId}/kerberos-identities/${created.id}` },
      });
    }),

    http.get(route(`${identities}/:identityId`), ({ params, request }) => {
      if (identitiesForbidden()) return forbiddenFor('/project/read');
      if (off()) return disabled('kerberos.identities');
      const projectId = String(params['projectId']);
      const id = String(params['identityId']);
      const identity = of(tenantOf(request)).identities.find(
        (candidate) => candidate.project_id === projectId && candidate.id === id,
      );
      return identity
        ? HttpResponse.json(identityView(identity), { headers: VND_IDENTITY })
        : identityNotFound(id);
    }),

    http.patch(route(`${identities}/:identityId`), async ({ params, request }) => {
      if (identitiesForbidden() || withoutAdmin()) return forbiddenFor('/project/edit');
      if (off()) return disabled('kerberos.identities');
      const tenant = tenantOf(request);
      const projectId = String(params['projectId']);
      const id = String(params['identityId']);
      const current = of(tenant);
      const identity = current.identities.find(
        (candidate) => candidate.project_id === projectId && candidate.id === id,
      );
      if (!identity) return identityNotFound(id);
      const operations = await bodyOf(request);
      if (!Array.isArray(operations)) return identityInvalid('a JSON Patch is expected');
      const draft = structuredClone(identity) as unknown as Record<string, unknown>;
      for (const operation of operations as { op: string; path: string; value?: unknown }[])
        applyPatch(draft, operation);
      if (draft['source'] !== identity.source) return identityInvalid('the source never changes');
      if (
        current.identities.some(
          (other) => other !== identity && other.project_id === projectId && other.name === draft['name'],
        )
      )
        return problem(
          409,
          'KERBEROS_IDENTITY_ALREADY_EXISTS',
          `The project already has the identity ${String(draft['name'])}`,
        );
      if (identity.source !== 'managed') {
        const {
          id: _id,
          project_id: _project,
          owner: _owner,
          created: _created,
          updated: _updated,
          enctypes_observed: _enctypes,
          kvno_observed_at: _observed,
          ...fields
        } = draft;
        if (identity.source === 'keytab') delete fields['kvno'];
        const refused = identityProblem(tenant, projectId, fields);
        if (refused) return refused;
      }
      const updated = { ...(draft as unknown as Identity), updated: new Date().toISOString() };
      current.identities = current.identities.map((candidate) =>
        candidate === identity ? updated : candidate,
      );
      return HttpResponse.json(identityView(updated), { headers: VND_IDENTITY });
    }),

    http.delete(route(`${identities}/:identityId`), ({ params, request }) => {
      if (identitiesForbidden() || withoutAdmin()) return forbiddenFor('/project/edit');
      if (off()) return disabled('kerberos.identities');
      const projectId = String(params['projectId']);
      const id = String(params['identityId']);
      const current = of(tenantOf(request));
      const identity = current.identities.find(
        (candidate) => candidate.project_id === projectId && candidate.id === id,
      );
      if (!identity) return identityNotFound(id);
      if (connectionDb.list(projectId).some((connection) => connection.kerberos_identity_id === id))
        return problem(
          409,
          'KERBEROS_IDENTITY_IN_USE',
          `A connection designates the identity ${identity.name}`,
        );
      current.identities = current.identities.filter((candidate) => candidate !== identity);
      return new HttpResponse(null, { status: 204 });
    }),
  ];
}

/** For the connection mock (`l07-handlers.ts`): the identity of a project, and whether identities are served. */
export const k2Identity = (tenant: string, projectId: string, id: string) =>
  of(tenant).identities.find((identity) => identity.project_id === projectId && identity.id === id);
export const k2IdentitiesOff = () => off();
