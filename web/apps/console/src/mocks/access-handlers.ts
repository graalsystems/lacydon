// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { runtimeEnv } from '@/lib/env';
import { accessDb } from './access-db';
import { dataDb } from './data-db';
import { multipartFiles } from './data-handlers';
import { applyPatch as applyPatchTo, CURRENT_USER, db, type ContractUser } from './db';
import { forbiddenFor, sansAdmin } from './sans-admin';
import { previewFile } from './file-preview-fixtures';
import { rangedResponse } from './ranged-response';

/**
 * Handlers MSW de l'aire **Accès** (lot L4) : utilisateurs, groupes, jetons (identités et
 * Applications), secrets, librairies, fournisseurs d'identité. Chemins, statuts et médias types du
 * contrat, validés contre `merged.yaml` par `handlers.contract.test.ts`.
 *
 * Le mock rend les valeurs secrètes que rend le BACKEND (voir `access-db.ts`) : c'est ce qui éprouve
 * le caviardage de la console. Créations en 201 (`ServerResponse.created`), suppressions en 202
 * sans corps, comme les autres routeurs IAM. Aucun 409 : le contrat n'en déclare sur aucune de ces
 * créations, et le comportement du backend sur un doublon n'est pas mesuré.
 *
 * `GET /users` et `GET /identities` restent dans `handlers.ts` (lot de gouvernance) ; ils servent
 * désormais l'état de `db.ts`, que ce module fait évoluer.
 */
const MEDIA = (resource: string) => ({ 'Content-Type': `application/vnd.graal.systems.v1.${resource}+json` });
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;
const notFound = (code: string, message: string) =>
  HttpResponse.json({ code, message }, { status: 404, headers: MEDIA('error') });
const badRequest = (code: string, reason: string) =>
  HttpResponse.json({ code, message: 'Bad request', reason }, { status: 400, headers: MEDIA('error') });
const accepted = () => new HttpResponse(null, { status: 202 });

/** Le routeur backend exige ce `Content-Type` exact sur certaines créations : sinon, 404. */
const hasMedia = (request: Request, resource: string) =>
  (request.headers.get('Content-Type') ?? '').includes(`vnd.graal.systems.v1.${resource}+json`);

type Operations = { op: string; path: string; value?: unknown }[];

/**
 * F8.8 : les règles de forme de `IdentityProviderTypes#problem`, messages compris (anglais, comme le
 * backend) — 400 `IDENTITY_PROVIDER_INVALID`. Une liaison à un annuaire dont l'hôte est en
 * `.invalid` (RFC 2606) est REFUSÉE, comme le test de connexion du backend avant création.
 */
const SOCIAL_PROVIDERS = ['google', 'github', 'gitlab', 'microsoft', 'linkedin-openid-connect'];
const ALL_PROVIDERS = [
  ...SOCIAL_PROVIDERS,
  'oidc',
  'keycloak-oidc',
  'saml',
  'ldap',
  'active-directory',
].sort();
const PROVIDER_KEYS: Record<'oidc' | 'saml' | 'directory', string[]> = {
  oidc: [
    'discovery_url',
    'authorization_url',
    'token_url',
    'issuer',
    'jwks_url',
    'userinfo_url',
    'logout_url',
    'default_scope',
    'sync_mode',
  ],
  saml: [
    'metadata_url',
    'sso_url',
    'slo_url',
    'entity_id',
    'signing_certificate',
    'name_id_format',
    'principal_type',
    'principal_attribute',
    'want_assertions_signed',
    'validate_signature',
    'sync_mode',
  ],
  directory: [
    'connection_url',
    'users_dn',
    'username_attribute',
    'rdn_attribute',
    'uuid_attribute',
    'user_object_classes',
    'search_scope',
    'custom_user_filter',
    'start_tls',
    'sync_period_seconds',
    'connection_timeout_ms',
  ],
};
const invalidProvider = (message: string) =>
  HttpResponse.json(
    { code: 'IDENTITY_PROVIDER_INVALID', message: `Identity provider invalid: ${message}` },
    { status: 400, headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' } },
  );

function urlProblem(
  metadata: Record<string, unknown>,
  keys: string[],
  schemes: string[],
): string | undefined {
  for (const key of keys) {
    const value = text(metadata[key]);
    if (!value) continue;
    try {
      const url = new URL(value);
      if (!schemes.includes(url.protocol.replace(/:$/u, '')) || !url.hostname)
        return `metadata.${key} must be an absolute ${[...schemes].sort().join(' or ')} URL`;
      if (url.username || url.password) return `metadata.${key} must not carry credentials`;
    } catch {
      return `metadata.${key} is not a URL`;
    }
  }
  return undefined;
}

export function identityProviderProblem(input: Record<string, unknown>): string | undefined {
  const type = text(input['type']);
  if (!type) return `type is required (one of ${ALL_PROVIDERS.join(', ')})`;
  if (!ALL_PROVIDERS.includes(type)) return `unsupported type ${type} (one of ${ALL_PROVIDERS.join(', ')})`;
  const clientId = text(input['client_id']);
  const secret = typeof input['client_secret'] === 'string' ? input['client_secret'] : '';
  if (SOCIAL_PROVIDERS.includes(type))
    return clientId && secret ? undefined : `client_id and client_secret are required for type ${type}`;
  const family =
    type === 'saml' ? 'saml' : type === 'ldap' || type === 'active-directory' ? 'directory' : 'oidc';
  const metadata = (input['metadata'] ?? {}) as Record<string, unknown>;
  const allowed = PROVIDER_KEYS[family];
  for (const key of Object.keys(metadata))
    if (!allowed.includes(key))
      return `unknown metadata key ${key} for type ${type} (allowed: ${[...allowed].sort().join(', ')})`;
  const has = (key: string) => text(metadata[key]) !== '';
  if (family === 'oidc') {
    if (!clientId || !secret) return `client_id and client_secret are required for type ${type}`;
    if (!has('discovery_url') && (!has('authorization_url') || !has('token_url')))
      return `metadata.discovery_url, or metadata.authorization_url and metadata.token_url, are required for type ${type}`;
    return urlProblem(
      metadata,
      ['discovery_url', 'authorization_url', 'token_url', 'jwks_url', 'userinfo_url', 'logout_url'],
      ['https', 'http'],
    );
  }
  if (family === 'saml') {
    if (!has('metadata_url') && (!has('sso_url') || !has('entity_id')))
      return 'metadata.metadata_url, or metadata.sso_url and metadata.entity_id, are required for type saml';
    const principal = text(metadata['principal_type']).toUpperCase();
    if (principal && !['SUBJECT', 'ATTRIBUTE', 'FRIENDLY_ATTRIBUTE'].includes(principal))
      return 'metadata.principal_type must be SUBJECT, ATTRIBUTE or FRIENDLY_ATTRIBUTE';
    return urlProblem(metadata, ['metadata_url', 'sso_url', 'slo_url'], ['https', 'http']);
  }
  if (!has('connection_url') || !has('users_dn'))
    return `metadata.connection_url and metadata.users_dn are required for type ${type}`;
  if (!clientId !== !secret)
    return `client_id (bind DN) and client_secret (bind credential) go together for type ${type}`;
  const scope = text(metadata['search_scope']);
  if (scope && !['one', 'subtree'].includes(scope)) return 'metadata.search_scope must be one or subtree';
  const url = urlProblem(metadata, ['connection_url'], ['ldap', 'ldaps']);
  if (url) return url;
  if (new URL(text(metadata['connection_url'])).hostname.endsWith('.invalid'))
    return `LDAP connection test failed: the directory at ${text(metadata['connection_url'])} refused the bind`;
  return undefined;
}

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');

/** `UserManager#anon` : le mot de passe est rendu masqué, jamais absent. */
export const MASKED_PASSWORD = '***************';
const anon = (user: ContractUser) => ({ ...user, password: MASKED_PASSWORD });

export function accessHandlers() {
  return [
    // --- utilisateurs --------------------------------------------------------
    http.get(route('/users/:userId/auditlogs'), ({ params }) => {
      const user = db.user(String(params['userId']));
      if (!user) return notFound('USER_NOT_FOUND', 'Utilisateur inconnu.');
      // 9a9b9a95 : ses propres connexions, ou qui lit l'audit du locataire (/tenant/admin, /audit/read).
      if (sansAdmin() && user.id !== CURRENT_USER.id) return forbiddenFor('/tenant/admin, /audit/read');
      return HttpResponse.json(
        db.auditLogsOf(user.id).map((entry) => ({ ...entry, user: anon(entry.user) })),
        { headers: MEDIA('auditlog') },
      );
    }),

    http.get(route('/users/:userId'), ({ params }) => {
      const user = db.user(String(params['userId']));
      if (!user) return notFound('USER_NOT_FOUND', 'Utilisateur inconnu.');
      return HttpResponse.json(anon(user), { headers: MEDIA('user') });
    }),

    http.post(route('/users'), async ({ request }) => {
      if (!hasMedia(request, 'user'))
        return notFound('not_found', 'Route inconnue (Content-Type : user+json).');
      const input = (await request.json()) as Record<string, unknown>;
      for (const field of ['username', 'firstname', 'lastname', 'email', 'password'])
        if (!text(input[field])) return badRequest('MISSING_PARAMETER', `${field} est obligatoire.`);
      const user = db.createUser({
        username: text(input['username']),
        firstname: text(input['firstname']),
        lastname: text(input['lastname']),
        email: text(input['email']),
        ...(text(input['description']) ? { description: text(input['description']) } : {}),
      });
      return HttpResponse.json(anon(user), { status: 201, headers: MEDIA('user') });
    }),

    http.patch(route('/users/:userId'), async ({ params, request }) => {
      const user = db.patchUser(String(params['userId']), (await request.json()) as Operations);
      if (!user) return notFound('USER_NOT_FOUND', 'Utilisateur inconnu.');
      return HttpResponse.json(anon(user), { headers: MEDIA('user') });
    }),

    http.delete(route('/users/:userId'), ({ params }) => {
      if (!db.deleteUser(String(params['userId']))) return notFound('USER_NOT_FOUND', 'Utilisateur inconnu.');
      return accepted();
    }),

    // --- groupes -------------------------------------------------------------
    http.get(route('/groups'), () => HttpResponse.json(db.groups(), { headers: MEDIA('group') })),

    http.get(route('/groups/:groupId'), ({ params }) => {
      const group = db.group(String(params['groupId']));
      if (!group) return notFound('GROUP_NOT_FOUND', 'Groupe inconnu.');
      return HttpResponse.json(group, { headers: MEDIA('group') });
    }),

    http.post(route('/groups'), async ({ request }) => {
      const input = (await request.json()) as Record<string, unknown>;
      if (!text(input['name'])) return badRequest('MISSING_PARAMETER', 'name est obligatoire.');
      const group = db.createGroup({
        name: text(input['name']),
        ...(text(input['description']) ? { description: text(input['description']) } : {}),
      });
      return HttpResponse.json(group, { status: 201, headers: MEDIA('group') });
    }),

    http.delete(route('/groups/:groupId'), ({ params }) => {
      // ADR 0121 : un groupe SCIM ne s'écrit que par l'annuaire (`GroupManager`, 409 `GROUP_MANAGED_BY_SCIM`).
      const groupId = String(params['groupId']);
      if (db.group(groupId)?.metadata?.['origin'] === 'scim')
        return HttpResponse.json(
          {
            code: 'GROUP_MANAGED_BY_SCIM',
            message: `Group ${groupId} is managed by the directory of the tenant (SCIM): change it there`,
          },
          { status: 409, headers: MEDIA('error') },
        );
      if (!db.deleteGroup(groupId)) return notFound('GROUP_NOT_FOUND', 'Groupe inconnu.');
      return accepted();
    }),

    // --- jetons d'agent (identités) -------------------------------------------
    http.get(route('/identities/:identityId'), ({ params }) => {
      const identity = db.identity(String(params['identityId']));
      if (!identity) return notFound('IDENTITY_NOT_FOUND', 'Identité inconnue.');
      return HttpResponse.json(identity, { headers: MEDIA('identity') });
    }),

    http.post(route('/identities'), async ({ request }) => {
      const input = (await request.json()) as Record<string, unknown>;
      if (!text(input['name'])) return badRequest('MISSING_PARAMETER', 'name est obligatoire.');
      const identity = db.createIdentity({
        name: text(input['name']),
        ...(text(input['description']) ? { description: text(input['description']) } : {}),
      });
      return HttpResponse.json(identity, { status: 201, headers: MEDIA('identity') });
    }),

    http.patch(route('/identities/:identityId'), async ({ params, request }) => {
      const identity = db.patchIdentity(String(params['identityId']), (await request.json()) as Operations);
      if (!identity) return notFound('IDENTITY_NOT_FOUND', 'Identité inconnue.');
      return HttpResponse.json(identity, { headers: MEDIA('identity') });
    }),

    http.delete(route('/identities/:identityId'), ({ params }) => {
      if (!db.deleteIdentity(String(params['identityId'])))
        return notFound('IDENTITY_NOT_FOUND', 'Identité inconnue.');
      return accepted();
    }),

    // --- jetons API (Applications) --------------------------------------------
    http.get(route('/applications'), () =>
      HttpResponse.json(db.applications(), { headers: MEDIA('application') }),
    ),

    http.get(route('/applications/:applicationId'), ({ params }) => {
      const application = db.application(String(params['applicationId']));
      if (!application) return notFound('APPLICATION_NOT_FOUND', 'Application inconnue.');
      return HttpResponse.json(application, { headers: MEDIA('application') });
    }),

    http.post(route('/applications'), async ({ request }) => {
      const input = (await request.json()) as Record<string, unknown>;
      if (!text(input['name'])) return badRequest('MISSING_PARAMETER', 'name est obligatoire.');
      const application = db.createApplication({
        name: text(input['name']),
        ...(text(input['description']) ? { description: text(input['description']) } : {}),
      });
      return HttpResponse.json(application, { status: 201, headers: MEDIA('application') });
    }),

    http.delete(route('/applications/:applicationId'), ({ params }) => {
      if (!db.deleteApplication(String(params['applicationId'])))
        return notFound('APPLICATION_NOT_FOUND', 'Application inconnue.');
      return accepted();
    }),

    // --- secrets ---------------------------------------------------------------
    http.get(route('/secrets'), () => HttpResponse.json(accessDb.secrets(), { headers: MEDIA('secret') })),

    http.get(route('/secrets/:secretId'), ({ params }) => {
      const secret = accessDb.secret(String(params['secretId']));
      if (!secret) return notFound('SECRET_NOT_FOUND', 'Secret inconnu.');
      return HttpResponse.json(secret, { headers: MEDIA('secret') });
    }),

    http.post(route('/secrets'), async ({ request }) => {
      if (!hasMedia(request, 'secret'))
        return notFound('not_found', 'Route inconnue (Content-Type : secret+json).');
      const input = (await request.json()) as Record<string, unknown>;
      if (!text(input['name'])) return badRequest('MISSING_PARAMETER', 'name est obligatoire.');
      if (typeof input['data'] !== 'string' || input['data'] === '')
        return badRequest('MISSING_PARAMETER', 'data est obligatoire.');
      const labels = input['labels'];
      const secret = accessDb.createSecret({
        name: text(input['name']),
        data: input['data'],
        ...(text(input['description']) ? { description: text(input['description']) } : {}),
        // Lot L07 : un secret de connexion naît avec ses labels (projet, `lowcode-host`).
        ...(labels && typeof labels === 'object' ? { labels: labels as Record<string, string> } : {}),
      });
      // Le clair revient à l'appelant (`SecretManager#createSecret`) : la console le caviarde.
      return HttpResponse.json(secret, { status: 201, headers: MEDIA('secret') });
    }),

    http.patch(route('/secrets/:secretId'), async ({ params, request }) => {
      const secret = accessDb.secret(String(params['secretId']));
      if (!secret) return notFound('PROJECT_NOT_FOUND', 'Secret inconnu.');
      const operations = (await request.clone().json()) as Operations;
      // 35499723 : la valeur d'une clé de bucket GÉRÉ ne se remplace pas (SecretManager#refuseManagedValueChange).
      const bucketId = (secret as { labels?: Record<string, string> }).labels?.['bucket'];
      if (
        bucketId &&
        dataDb.bucket(bucketId)?.uri?.type === 'managed' &&
        operations.some((op) => op.path === '/data')
      )
        return badRequest(
          'SECRET_MANAGED',
          `Secret ${secret.id} is managed by the platform (keys of managed bucket ${bucketId})`,
        );
      // Média `project` : c'est ce qu'émet `SecretHandler#updateSecret` (`Constants.DATA_PROJECT`),
      // écart déclaré dans `handlers.contract.test.ts`.
      return HttpResponse.json(accessDb.patchSecret(secret, (await request.json()) as Operations), {
        headers: MEDIA('project'),
      });
    }),

    http.delete(route('/secrets/:secretId'), ({ params }) => {
      if (!accessDb.deleteSecret(String(params['secretId'])))
        return notFound('SECRET_NOT_FOUND', 'Secret inconnu.');
      return accepted();
    }),

    // --- librairies ------------------------------------------------------------
    http.get(route('/libraries'), () =>
      HttpResponse.json(accessDb.libraries(), { headers: MEDIA('blobmetadata') }),
    ),

    /** Multipart, une pièce `filename` par fichier ; `Accept` compatible `blobmetadata+json` exigé. */
    http.post(route('/libraries'), async ({ request }) => {
      if (!(request.headers.get('Content-Type') ?? '').startsWith('multipart/form-data'))
        return notFound('not_found', 'Route inconnue (Content-Type : multipart/form-data).');
      const accept = request.headers.get('Accept') ?? '*/*';
      if (!/\*\/\*|application\/\*\+json|blobmetadata\+json/u.test(accept))
        return notFound('not_found', 'Route inconnue (Accept : blobmetadata+json).');
      // Même lecteur que le dépôt dans un bucket : sous vitest, `formData()` de Node lève sur un corps
      // encodé par jsdom (voir `multipartFiles`).
      const files = await multipartFiles(request);
      if (files.length === 0) return badRequest('MISSING_PARAMETER', 'Aucun fichier.');
      const created = files.map((file) =>
        accessDb.addLibrary({ filename: file.name, size: file.size, content_type: file.type }),
      );
      return HttpResponse.json(created, { status: 201, headers: MEDIA('blobmetadata') });
    }),

    http.get(route('/libraries/:libraryId'), ({ params, request }) => {
      const library = accessDb.library(String(params['libraryId']));
      if (!library) return notFound('LIBRARY_NOT_FOUND', 'Librairie inconnue.');
      return rangedResponse(request, previewFile(library.filename), {
        'Content-Type': 'application/octet-stream',
        'Content-Disposition': `attachment; filename="${library.filename}"`,
      });
    }),

    http.delete(route('/libraries/:libraryId'), ({ params }) => {
      // Membre ordinaire (e2e : sessionStorage['graal.mock.sans-admin'] = '1') : les bibliothèques du
      // mock ne sont pas les siennes — 403, comme le backend pour qui n'est ni propriétaire ni admin.
      if (sansAdmin()) return forbiddenFor('/tenant/admin');
      if (!accessDb.deleteLibrary(String(params['libraryId'])))
        return notFound('LIBRARY_NOT_FOUND', 'Librairie inconnue.');
      return accepted();
    }),

    // --- fournisseurs d'identité ---------------------------------------------
    http.get(route('/identity-providers'), () =>
      HttpResponse.json(accessDb.identityProviders(), { headers: MEDIA('identity-provider') }),
    ),

    http.get(route('/identity-providers/:identityProviderId'), ({ params }) => {
      const provider = accessDb.identityProvider(String(params['identityProviderId']));
      if (!provider) return notFound('IDENTITY_PROVIDER_NOT_FOUND', 'Fournisseur inconnu.');
      return HttpResponse.json(provider, { headers: MEDIA('identity-provider') });
    }),

    http.post(route('/identity-providers'), async ({ request }) => {
      const input = (await request.json()) as Record<string, unknown>;
      if (!text(input['name'])) return badRequest('MISSING_PARAMETER', 'name est obligatoire.');
      const problem = identityProviderProblem(input);
      if (problem) return invalidProvider(problem);
      const metadata = Object.fromEntries(
        Object.entries((input['metadata'] ?? {}) as Record<string, unknown>).map(([key, value]) => [
          key,
          String(value),
        ]),
      );
      const provider = accessDb.createIdentityProvider({
        name: text(input['name']),
        type: text(input['type']),
        ...(text(input['client_id']) ? { client_id: text(input['client_id']) } : {}),
        ...(typeof input['client_secret'] === 'string' && input['client_secret'] !== ''
          ? { client_secret: input['client_secret'] }
          : {}),
        ...(text(input['description']) ? { description: text(input['description']) } : {}),
        metadata,
      });
      return HttpResponse.json(provider, { status: 201, headers: MEDIA('identity-provider') });
    }),

    http.patch(route('/identity-providers/:identityProviderId'), async ({ params, request }) => {
      const provider = accessDb.identityProvider(String(params['identityProviderId']));
      if (!provider) return notFound('IDENTITY_NOT_FOUND', 'Fournisseur inconnu.');
      const operations = (await request.json()) as Operations;
      // `IdentityProviderHandler#updateIdentityProvider` : le secret se remplace, ne se retire pas ;
      // le type ne change pas ; une configuration changée repasse les règles de la création.
      if (operations.some((operation) => operation.path === '/client_secret' && operation.op === 'remove'))
        return invalidProvider('its client_secret can be replaced, not removed');
      const candidate = structuredClone(provider) as Record<string, unknown>;
      for (const operation of operations) applyPatchTo(candidate, operation);
      if (candidate['type'] !== provider.type)
        return HttpResponse.json(
          {
            code: 'IDENTITY_PROVIDER_TYPE_IMMUTABLE',
            message: `The type of identity provider ${provider.id} cannot change`,
          },
          { status: 400, headers: MEDIA('error') },
        );
      if (JSON.stringify(candidate['metadata'] ?? {}) !== JSON.stringify(provider.metadata ?? {})) {
        const problem = identityProviderProblem(candidate);
        if (problem) return invalidProvider(problem);
      }
      return HttpResponse.json(accessDb.patchIdentityProvider(provider, operations), {
        headers: MEDIA('identity-provider'),
      });
    }),

    http.delete(route('/identity-providers/:identityProviderId'), ({ params }) => {
      if (!accessDb.deleteIdentityProvider(String(params['identityProviderId'])))
        return notFound('IDENTITY_PROVIDER_NOT_FOUND', 'Fournisseur inconnu.');
      return accepted();
    }),
  ];
}
