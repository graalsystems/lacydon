// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { runtimeEnv } from '@/lib/env';
import { accessDb } from './access-db';
import { dataDb } from './data-db';
import { multipartFiles } from './data-handlers';
import { applyPatch as applyPatchTo, CURRENT_USER, db, type ContractUser } from './db';
import { forbiddenFor, withoutAdmin } from './no-admin';
import { previewFile } from './file-preview-fixtures';
import { rangedResponse } from './ranged-response';

/**
 * MSW handlers of the **Access** area (lot L4): users, groups, tokens (identities and
 * Applications), secrets, libraries, identity providers. Paths, statuses and media types of the
 * contract, validated against `merged.yaml` by `handlers.contract.test.ts`.
 *
 * The mock returns the secret values that the BACKEND returns (see `access-db.ts`): that is what tests
 * the console's redaction. Creations in 201 (`ServerResponse.created`), deletions in 202
 * without body, like the other IAM routers. No 409: the contract declares none on any of these
 * creations, and the backend behavior on a duplicate is not measured.
 *
 * `GET /users` and `GET /identities` stay in `handlers.ts` (governance lot); they now serve
 * the state of `db.ts`, which this module evolves.
 */
const MEDIA = (resource: string) => ({ 'Content-Type': `application/vnd.graal.systems.v1.${resource}+json` });
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;
const notFound = (code: string, message: string) =>
  HttpResponse.json({ code, message }, { status: 404, headers: MEDIA('error') });
const badRequest = (code: string, reason: string) =>
  HttpResponse.json({ code, message: 'Bad request', reason }, { status: 400, headers: MEDIA('error') });
const accepted = () => new HttpResponse(null, { status: 202 });

/** The backend router requires this exact `Content-Type` on some creations: otherwise, 404. */
const hasMedia = (request: Request, resource: string) =>
  (request.headers.get('Content-Type') ?? '').includes(`vnd.graal.systems.v1.${resource}+json`);

type Operations = { op: string; path: string; value?: unknown }[];

/**
 * F8.8: the shape rules of `IdentityProviderTypes#problem`, messages included (English, like the
 * backend) — 400 `IDENTITY_PROVIDER_INVALID`. A link to a directory whose host is in
 * `.invalid` (RFC 2606) is REFUSED, like the backend connection test before creation.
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

/** `UserManager#anon`: the password is returned masked, never absent. */
export const MASKED_PASSWORD = '***************';
const anon = (user: ContractUser) => ({ ...user, password: MASKED_PASSWORD });

export function accessHandlers() {
  return [
    // --- users --------------------------------------------------------
    http.get(route('/users/:userId/auditlogs'), ({ params }) => {
      const user = db.user(String(params['userId']));
      if (!user) return notFound('USER_NOT_FOUND', 'Unknown user.');
      // 9a9b9a95: one's own sign-ins, or whoever reads the tenant audit (/tenant/admin, /audit/read).
      if (withoutAdmin() && user.id !== CURRENT_USER.id) return forbiddenFor('/tenant/admin, /audit/read');
      return HttpResponse.json(
        db.auditLogsOf(user.id).map((entry) => ({ ...entry, user: anon(entry.user) })),
        { headers: MEDIA('auditlog') },
      );
    }),

    http.get(route('/users/:userId'), ({ params }) => {
      const user = db.user(String(params['userId']));
      if (!user) return notFound('USER_NOT_FOUND', 'Unknown user.');
      return HttpResponse.json(anon(user), { headers: MEDIA('user') });
    }),

    http.post(route('/users'), async ({ request }) => {
      if (!hasMedia(request, 'user'))
        return notFound('not_found', 'Route unknown (Content-Type : user+json).');
      const input = (await request.json()) as Record<string, unknown>;
      for (const field of ['username', 'firstname', 'lastname', 'email', 'password'])
        if (!text(input[field])) return badRequest('MISSING_PARAMETER', `${field} is required.`);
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
      if (!user) return notFound('USER_NOT_FOUND', 'Unknown user.');
      return HttpResponse.json(anon(user), { headers: MEDIA('user') });
    }),

    http.delete(route('/users/:userId'), ({ params }) => {
      if (!db.deleteUser(String(params['userId']))) return notFound('USER_NOT_FOUND', 'Unknown user.');
      return accepted();
    }),

    // --- groups -------------------------------------------------------------
    http.get(route('/groups'), () => HttpResponse.json(db.groups(), { headers: MEDIA('group') })),

    http.get(route('/groups/:groupId'), ({ params }) => {
      const group = db.group(String(params['groupId']));
      if (!group) return notFound('GROUP_NOT_FOUND', 'Unknown group.');
      return HttpResponse.json(group, { headers: MEDIA('group') });
    }),

    http.post(route('/groups'), async ({ request }) => {
      const input = (await request.json()) as Record<string, unknown>;
      if (!text(input['name'])) return badRequest('MISSING_PARAMETER', 'name is required.');
      const group = db.createGroup({
        name: text(input['name']),
        ...(text(input['description']) ? { description: text(input['description']) } : {}),
      });
      return HttpResponse.json(group, { status: 201, headers: MEDIA('group') });
    }),

    http.delete(route('/groups/:groupId'), ({ params }) => {
      // ADR 0121: a SCIM group is written only by the directory (`GroupManager`, 409 `GROUP_MANAGED_BY_SCIM`).
      const groupId = String(params['groupId']);
      if (db.group(groupId)?.metadata?.['origin'] === 'scim')
        return HttpResponse.json(
          {
            code: 'GROUP_MANAGED_BY_SCIM',
            message: `Group ${groupId} is managed by the directory of the tenant (SCIM): change it there`,
          },
          { status: 409, headers: MEDIA('error') },
        );
      if (!db.deleteGroup(groupId)) return notFound('GROUP_NOT_FOUND', 'Unknown group.');
      return accepted();
    }),

    // --- agent tokens (identities) --------------------------------------------
    http.get(route('/identities/:identityId'), ({ params }) => {
      const identity = db.identity(String(params['identityId']));
      if (!identity) return notFound('IDENTITY_NOT_FOUND', 'Unknown identity.');
      return HttpResponse.json(identity, { headers: MEDIA('identity') });
    }),

    http.post(route('/identities'), async ({ request }) => {
      const input = (await request.json()) as Record<string, unknown>;
      if (!text(input['name'])) return badRequest('MISSING_PARAMETER', 'name is required.');
      const identity = db.createIdentity({
        name: text(input['name']),
        ...(text(input['description']) ? { description: text(input['description']) } : {}),
      });
      return HttpResponse.json(identity, { status: 201, headers: MEDIA('identity') });
    }),

    http.patch(route('/identities/:identityId'), async ({ params, request }) => {
      const identity = db.patchIdentity(String(params['identityId']), (await request.json()) as Operations);
      if (!identity) return notFound('IDENTITY_NOT_FOUND', 'Unknown identity.');
      return HttpResponse.json(identity, { headers: MEDIA('identity') });
    }),

    http.delete(route('/identities/:identityId'), ({ params }) => {
      if (!db.deleteIdentity(String(params['identityId'])))
        return notFound('IDENTITY_NOT_FOUND', 'Unknown identity.');
      return accepted();
    }),

    // --- tokens API (Applications) --------------------------------------------
    http.get(route('/applications'), () =>
      HttpResponse.json(db.applications(), { headers: MEDIA('application') }),
    ),

    http.get(route('/applications/:applicationId'), ({ params }) => {
      const application = db.application(String(params['applicationId']));
      if (!application) return notFound('APPLICATION_NOT_FOUND', 'Application unknown.');
      return HttpResponse.json(application, { headers: MEDIA('application') });
    }),

    http.post(route('/applications'), async ({ request }) => {
      const input = (await request.json()) as Record<string, unknown>;
      if (!text(input['name'])) return badRequest('MISSING_PARAMETER', 'name is required.');
      const application = db.createApplication({
        name: text(input['name']),
        ...(text(input['description']) ? { description: text(input['description']) } : {}),
      });
      return HttpResponse.json(application, { status: 201, headers: MEDIA('application') });
    }),

    http.delete(route('/applications/:applicationId'), ({ params }) => {
      if (!db.deleteApplication(String(params['applicationId'])))
        return notFound('APPLICATION_NOT_FOUND', 'Application unknown.');
      return accepted();
    }),

    // --- secrets ---------------------------------------------------------------
    http.get(route('/secrets'), () => HttpResponse.json(accessDb.secrets(), { headers: MEDIA('secret') })),

    http.get(route('/secrets/:secretId'), ({ params }) => {
      const secret = accessDb.secret(String(params['secretId']));
      if (!secret) return notFound('SECRET_NOT_FOUND', 'Secret unknown.');
      return HttpResponse.json(secret, { headers: MEDIA('secret') });
    }),

    http.post(route('/secrets'), async ({ request }) => {
      if (!hasMedia(request, 'secret'))
        return notFound('not_found', 'Route unknown (Content-Type : secret+json).');
      const input = (await request.json()) as Record<string, unknown>;
      if (!text(input['name'])) return badRequest('MISSING_PARAMETER', 'name is required.');
      if (typeof input['data'] !== 'string' || input['data'] === '')
        return badRequest('MISSING_PARAMETER', 'data is required.');
      const labels = input['labels'];
      const secret = accessDb.createSecret({
        name: text(input['name']),
        data: input['data'],
        ...(text(input['description']) ? { description: text(input['description']) } : {}),
        // Lot L07: a connection secret is born with its labels (project, `lowcode-host`).
        ...(labels && typeof labels === 'object' ? { labels: labels as Record<string, string> } : {}),
      });
      // The clear value comes back to the caller (`SecretManager#createSecret`): the console redacts it.
      return HttpResponse.json(secret, { status: 201, headers: MEDIA('secret') });
    }),

    http.patch(route('/secrets/:secretId'), async ({ params, request }) => {
      const secret = accessDb.secret(String(params['secretId']));
      if (!secret) return notFound('PROJECT_NOT_FOUND', 'Secret unknown.');
      const operations = (await request.clone().json()) as Operations;
      // 35499723: the value of a MANAGED bucket key cannot be replaced (SecretManager#refuseManagedValueChange).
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
      // `project` media type: it is what `SecretHandler#updateSecret` emits (`Constants.DATA_PROJECT`),
      // deviation declared in `handlers.contract.test.ts`.
      return HttpResponse.json(accessDb.patchSecret(secret, (await request.json()) as Operations), {
        headers: MEDIA('project'),
      });
    }),

    http.delete(route('/secrets/:secretId'), ({ params }) => {
      if (!accessDb.deleteSecret(String(params['secretId'])))
        return notFound('SECRET_NOT_FOUND', 'Secret unknown.');
      return accepted();
    }),

    // --- libraries ------------------------------------------------------------
    http.get(route('/libraries'), () =>
      HttpResponse.json(accessDb.libraries(), { headers: MEDIA('blobmetadata') }),
    ),

    /** Multipart, one `filename` part per file; `Accept` compatible with `blobmetadata+json` required. */
    http.post(route('/libraries'), async ({ request }) => {
      if (!(request.headers.get('Content-Type') ?? '').startsWith('multipart/form-data'))
        return notFound('not_found', 'Route unknown (Content-Type : multipart/form-data).');
      const accept = request.headers.get('Accept') ?? '*/*';
      if (!/\*\/\*|application\/\*\+json|blobmetadata\+json/u.test(accept))
        return notFound('not_found', 'Route unknown (Accept : blobmetadata+json).');
      // Same reader as the upload into a bucket: under vitest, Node's `formData()` throws on a body
      // encoded by jsdom (see `multipartFiles`).
      const files = await multipartFiles(request);
      if (files.length === 0) return badRequest('MISSING_PARAMETER', 'No file.');
      const created = files.map((file) =>
        accessDb.addLibrary({ filename: file.name, size: file.size, content_type: file.type }),
      );
      return HttpResponse.json(created, { status: 201, headers: MEDIA('blobmetadata') });
    }),

    http.get(route('/libraries/:libraryId'), ({ params, request }) => {
      const library = accessDb.library(String(params['libraryId']));
      if (!library) return notFound('LIBRARY_NOT_FOUND', 'Unknown library.');
      return rangedResponse(request, previewFile(library.filename), {
        'Content-Type': 'application/octet-stream',
        'Content-Disposition': `attachment; filename="${library.filename}"`,
      });
    }),

    http.delete(route('/libraries/:libraryId'), ({ params }) => {
      // Ordinary member (e2e: sessionStorage['graal.mock.no-admin'] = '1'): the mock's libraries are
      // not theirs — 403, like the backend for someone who is neither owner nor admin.
      if (withoutAdmin()) return forbiddenFor('/tenant/admin');
      if (!accessDb.deleteLibrary(String(params['libraryId'])))
        return notFound('LIBRARY_NOT_FOUND', 'Unknown library.');
      return accepted();
    }),

    // --- identity providers --------------------------------------------------
    http.get(route('/identity-providers'), () =>
      HttpResponse.json(accessDb.identityProviders(), { headers: MEDIA('identity-provider') }),
    ),

    http.get(route('/identity-providers/:identityProviderId'), ({ params }) => {
      const provider = accessDb.identityProvider(String(params['identityProviderId']));
      if (!provider) return notFound('IDENTITY_PROVIDER_NOT_FOUND', 'Unknown provider.');
      return HttpResponse.json(provider, { headers: MEDIA('identity-provider') });
    }),

    http.post(route('/identity-providers'), async ({ request }) => {
      const input = (await request.json()) as Record<string, unknown>;
      if (!text(input['name'])) return badRequest('MISSING_PARAMETER', 'name is required.');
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
      if (!provider) return notFound('IDENTITY_NOT_FOUND', 'Unknown provider.');
      const operations = (await request.json()) as Operations;
      // `IdentityProviderHandler#updateIdentityProvider`: the secret is replaced, not removed;
      // the type does not change; a changed configuration goes through the creation rules again.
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
        return notFound('IDENTITY_PROVIDER_NOT_FOUND', 'Unknown provider.');
      return accepted();
    }),
  ];
}
