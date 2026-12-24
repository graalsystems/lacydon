// SPDX-License-Identifier: Apache-2.0
import { apiFetch, type JsonPatchOperation } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';
import { listAssignments, type ContractAuditLog, type ContractIdentity } from '@/api/contract';
import { queryKeys } from '@/api/queries';
import { redact, redactAll } from '@/api/redact';
import type { DownloadSource } from '@/features/data/file-preview/capped-read';

/**
 * **Access and governance** area (lot L4) — operations of the `application`, `identity`, `secret`,
 * `library`, `user`, `group` and `identity-provider` tags of `merged.yaml`.
 *
 * TODO generated client: none of these operations is in the console client
 * (`src/api/contract.ts`), and `web/packages/api` is regenerated from `backend/protocol` by C7.
 * These local typed calls go away in favor of the orval client once it is there.
 *
 * **A secret value never leaves this module.** The backend returns several of them on reads,
 * and it is no detail (code reading, 27/09 review):
 *   - `GET /applications[/{id}]` returned `remote_application_secret` IN CLEAR TEXT on every read
 *     (`KeycloakRemoteApplicationRegistryAdapter#enrichApplicationFromRemoteData`, removed on
 *     2026-10-06 by SEC-10: the secret is now only returned at creation);
 *   - `GET /secrets/{id}` returns `data` UNSEALED (`SecretManager#findSecretById` → `open`), the list
 *     returns the sealed value, `PATCH` returns the clear text;
 *   - `GET /identities[/{id}]` returns `secret` unsealed to an administrator (`Views.Internal`);
 *   - `GET /identity-providers[/{id}]` returns `client_secret` as it is in the database, unsealed
 *     (RT-17 review);
 *   - `User.password` is `***************` on read (`UserManager#anon`), but not in the
 *     rows of `GET /assignments` (`RoleManager#principalOf` reads the table without `anon`).
 * So every read goes through `redact` BEFORE entering the TanStack Query cache: the value
 * reaches neither a component, nor the developer tools, nor a capture. The only two
 * exceptions are the CREATION responses of a token, whose secret is returned once
 * (`CreatedToken`), and never cached.
 */

// --- contract shapes (without their secret values) -----------------------------

/** `Application`: personal API token, `client_credentials` Keycloak client whose id is `id`. */
export type ContractApplication = {
  id?: string;
  user_id?: string;
  name?: string;
  tenant_id?: string;
  remote_application_id?: string;
  description?: string;
  created?: string;
  updated?: string;
  metadata?: Record<string, unknown>;
  locked?: boolean;
};

/** `Secret` without `data`: the value is entered, replaced, not read back. */
export type ContractSecret = {
  id?: string;
  name?: string;
  description?: string;
  created?: string;
  updated?: string;
  labels?: Record<string, string>;
  metadata?: Record<string, unknown>;
};

/** `BlobMetadata` of a library: `key` is the identifier (a UUID in the backend). */
export type ContractLibrary = {
  key?: string;
  /** String in the contract, number in the backend (`BlobMetadata.java`: `Long size`). */
  size?: string | number;
  filename?: string | null;
  last_modified?: string;
  content_type?: string;
};

/** `User` without `password`. */
export type ContractMember = {
  id?: string;
  /** The Keycloak `sub` (`User.remote_user_id`): a user's Kerberos principal is frozen on it (ADR 0114). */
  remote_user_id?: string;
  username?: string;
  firstname?: string;
  lastname?: string;
  email?: string;
  description?: string;
  origin?: string;
  created?: string;
  updated?: string;
  metadata?: Record<string, unknown>;
  locked?: boolean;
};

export type ContractGroup = {
  id?: string;
  name?: string;
  tenant_id?: string;
  description?: string;
  created?: string;
  updated?: string;
  metadata?: Record<string, unknown>;
  locked?: boolean;
};

/** `IdentityProvider` without `client_secret`. `type` = the Keycloak provider (`microsoft`, `google`…). */
export type ContractIdentityProvider = {
  id?: string;
  type?: string;
  name?: string;
  tenant_id?: string;
  client_id?: string;
  description?: string;
  created?: string;
  updated?: string;
  metadata?: Record<string, unknown>;
};

/** What the creation of a token returns: the identity, and its secret — only once. */
export type CreatedToken<T> = { resource: T; clientId: string; secret: string | undefined };

// --- caviardage : `src/api/redact.ts` ---------------------------------------------

const enc = encodeURIComponent;
const text = (value: unknown) => (typeof value === 'string' ? value : undefined);

// --- tokens: Applications (personal API tokens) -------------------------------

export const listApplications = (signal?: AbortSignal) =>
  apiFetch<ContractApplication[]>({ url: '/applications', method: 'GET', signal }).then(redactAll);

export const getApplication = (applicationId: string, signal?: AbortSignal) =>
  apiFetch<ContractApplication>({ url: `/applications/${enc(applicationId)}`, method: 'GET', signal }).then(
    redact,
  );

/**
 * `POST /applications`. The Keycloak client has as `clientId` the `id` of the Application
 * (`KeycloakRemoteApplicationRegistryAdapter#mapToClientRepresentation`); its secret is
 * `remote_application_secret`. It is returned to the caller, never to the cache.
 */
export async function createApplication(input: {
  name: string;
  description?: string;
}): Promise<CreatedToken<ContractApplication>> {
  const created = await apiFetch<ContractApplication & { remote_application_secret?: string }>({
    url: '/applications',
    method: 'POST',
    data: input,
    resource: 'application',
  });
  return {
    resource: redact(created),
    clientId: created.id ?? '',
    secret: text(created.remote_application_secret),
  };
}

export const deleteApplication = (applicationId: string) =>
  apiFetch<void>({ url: `/applications/${enc(applicationId)}`, method: 'DELETE' });

// --- tokens: Identities (agent tokens, permissions by assignment only) --------

export const getIdentity = (identityId: string, signal?: AbortSignal) =>
  apiFetch<ContractIdentity>({ url: `/identities/${enc(identityId)}`, method: 'GET', signal }).then(redact);

/**
 * `POST /identities`. The backend forces `type: 'internal'` (`IdentityManager#createIdentity`); the
 * Keycloak `clientId` is the identity's `id`, its secret is returned in clear text ONCE (`secret`).
 */
export async function createIdentity(input: {
  name: string;
  description?: string;
}): Promise<CreatedToken<ContractIdentity>> {
  const created = await apiFetch<ContractIdentity & { secret?: string }>({
    url: '/identities',
    method: 'POST',
    data: { ...input, type: 'internal' },
    resource: 'identity',
  });
  return { resource: redact(created), clientId: created.id ?? '', secret: text(created.secret) };
}

export const patchIdentity = (identityId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractIdentity>({
    url: `/identities/${enc(identityId)}`,
    method: 'PATCH',
    data: operations,
  }).then(redact);

export const deleteIdentity = (identityId: string) =>
  apiFetch<void>({ url: `/identities/${enc(identityId)}`, method: 'DELETE' });

// --- secrets ---------------------------------------------------------------------

/** `GET /secrets` — bare array, filtered by `/secret/read` on the backend side. */
export const listSecrets = (signal?: AbortSignal) =>
  apiFetch<ContractSecret[]>({ url: '/secrets', method: 'GET', signal }).then(redactAll);

/** `GET /secrets/{id}` — NEVER with `?data` (`findSecretDataById`): the console does not read back a value. */
export const getSecret = (secretId: string, signal?: AbortSignal) =>
  apiFetch<ContractSecret>({ url: `/secrets/${enc(secretId)}`, method: 'GET', signal }).then(redact);

export const createSecret = (input: {
  name: string;
  description?: string;
  data: string;
  labels?: Record<string, string>;
}) =>
  apiFetch<ContractSecret>({ url: '/secrets', method: 'POST', data: input, resource: 'secret' }).then(redact);

/** Editing AND value replacement (`replace /data`): the response carries the clear text, redacted here. */
export const patchSecret = (secretId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractSecret>({ url: `/secrets/${enc(secretId)}`, method: 'PATCH', data: operations }).then(
    redact,
  );

export const deleteSecret = (secretId: string) =>
  apiFetch<void>({ url: `/secrets/${enc(secretId)}`, method: 'DELETE' });

// --- libraries ------------------------------------------------------------------

/** `GET /libraries` — `BlobMetadata[]`, without pagination in the contract. */
export const listLibraries = (signal?: AbortSignal) =>
  apiFetch<ContractLibrary[]>({ url: '/libraries', method: 'GET', signal });

/**
 * `POST /libraries`, multipart: one `filename` part per file (`uploadLibrary`). The router
 * requires `Content-Type: multipart/form-data` (set by the browser with its boundary) and an
 * `Accept` compatible with `blobmetadata+json` — the client's default `application/*+json` is.
 * Response: 201 and the `BlobMetadata` of the uploaded files.
 */
export const uploadLibraries = (files: readonly File[]) => {
  const form = new FormData();
  for (const file of files) form.append('filename', file, file.name);
  return apiFetch<ContractLibrary[]>({ url: '/libraries', method: 'POST', body: form });
};

/**
 * `GET /libraries/{id}` (`downloadLibrary`) — the binary. Without `?metadata`, the router does not take
 * the metadata route (`accept(blobmetadata+json)` AND `metadata` in the query).
 */
export const downloadLibrary = (libraryId: string) =>
  apiFetch<Blob>({ url: `/libraries/${enc(libraryId)}`, method: 'GET', responseType: 'blob' });

/** The same request as {@link downloadLibrary}, described for the preview (capped read, `capped-read.ts`). */
export const librarySource = (libraryId: string): DownloadSource => ({ url: `/libraries/${enc(libraryId)}` });

export const deleteLibrary = (libraryId: string) =>
  apiFetch<void>({ url: `/libraries/${enc(libraryId)}`, method: 'DELETE' });

// --- users ----------------------------------------------------------------

export const listMembers = (signal?: AbortSignal) =>
  apiFetch<ContractMember[]>({ url: '/users', method: 'GET', signal }).then(redactAll);

export const getMember = (userId: string, signal?: AbortSignal) =>
  apiFetch<ContractMember>({ url: `/users/${enc(userId)}`, method: 'GET', signal }).then(redact);

/**
 * `POST /users` — the router requires the exact `Content-Type: …user+json`. The initial password goes
 * here and nowhere else; Keycloak holds it afterwards (`KeycloakRemoteUserRegistryAdapter`).
 */
export const createMember = (input: {
  username: string;
  firstname: string;
  lastname: string;
  email: string;
  password: string;
  description?: string;
}) => apiFetch<ContractMember>({ url: '/users', method: 'POST', data: input, resource: 'user' }).then(redact);

export const patchMember = (userId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractMember>({ url: `/users/${enc(userId)}`, method: 'PATCH', data: operations }).then(redact);

export const deleteMember = (userId: string) =>
  apiFetch<void>({ url: `/users/${enc(userId)}`, method: 'DELETE' });

/** `GET /users/{id}/auditlogs` — this user's sign-ins (same shape as `/auditlogs`). */
export const listMemberAuditLogs = (userId: string, signal?: AbortSignal) =>
  apiFetch<ContractAuditLog[]>({ url: `/users/${enc(userId)}/auditlogs`, method: 'GET', signal }).then(
    (logs) => (logs ?? []).map((log) => ({ ...log, ...(log.user ? { user: redact(log.user) } : {}) })),
  );

// --- groups ---------------------------------------------------------------------

export const listGroups = (signal?: AbortSignal) =>
  apiFetch<ContractGroup[]>({ url: '/groups', method: 'GET', signal });

export const getGroup = (groupId: string, signal?: AbortSignal) =>
  apiFetch<ContractGroup>({ url: `/groups/${enc(groupId)}`, method: 'GET', signal });

export const createGroup = (input: { name: string; description?: string }) =>
  apiFetch<ContractGroup>({ url: '/groups', method: 'POST', data: input, resource: 'group' });

export const deleteGroup = (groupId: string) =>
  apiFetch<void>({ url: `/groups/${enc(groupId)}`, method: 'DELETE' });

// --- identity providers -----------------------------------------------------

export const listIdentityProviders = (signal?: AbortSignal) =>
  apiFetch<ContractIdentityProvider[]>({ url: '/identity-providers', method: 'GET', signal }).then(redactAll);

export const getIdentityProvider = (identityProviderId: string, signal?: AbortSignal) =>
  apiFetch<ContractIdentityProvider>({
    url: `/identity-providers/${enc(identityProviderId)}`,
    method: 'GET',
    signal,
  }).then(redact);

export const createIdentityProvider = (input: {
  name: string;
  type: string;
  /** The OIDC client id, or the bind DN of a directory; absent for SAML. */
  client_id?: string;
  /** Write only: the client secret, or the bind password. */
  client_secret?: string;
  description?: string;
  /** F8.8: the type configuration, under the exact keys of the backend. */
  metadata?: Record<string, string>;
}) =>
  apiFetch<ContractIdentityProvider>({
    url: '/identity-providers',
    method: 'POST',
    data: input,
    resource: 'identity-provider',
  }).then(redact);

export const patchIdentityProvider = (identityProviderId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractIdentityProvider>({
    url: `/identity-providers/${enc(identityProviderId)}`,
    method: 'PATCH',
    data: operations,
  }).then(redact);

export const deleteIdentityProvider = (identityProviderId: string) =>
  apiFetch<void>({ url: `/identity-providers/${enc(identityProviderId)}`, method: 'DELETE' });

// --- queries --------------------------------------------------------------------

export const accessKeys = {
  applications: (tenant: string) => [tenant, 'applications'] as const,
  application: (tenant: string, id: string) => [tenant, 'application', id] as const,
  identity: (tenant: string, id: string) => [tenant, 'identity', id] as const,
  secrets: (tenant: string) => [tenant, 'secrets'] as const,
  secret: (tenant: string, id: string) => [tenant, 'secret', id] as const,
  libraries: (tenant: string) => [tenant, 'libraries'] as const,
  members: (tenant: string) => [tenant, 'members'] as const,
  member: (tenant: string, id: string) => [tenant, 'member', id] as const,
  memberAudit: (tenant: string, id: string) => [tenant, 'member', id, 'auditlogs'] as const,
  groups: (tenant: string) => [tenant, 'groups'] as const,
  group: (tenant: string, id: string) => [tenant, 'group', id] as const,
  identityProviders: (tenant: string) => [tenant, 'identity-providers'] as const,
  identityProvider: (tenant: string, id: string) => [tenant, 'identity-provider', id] as const,
};

export const applicationsQuery = (tenant: string) =>
  queryOptions({
    queryKey: accessKeys.applications(tenant),
    queryFn: ({ signal }) => listApplications(signal),
  });

export const applicationQuery = (tenant: string, id: string) =>
  queryOptions({
    queryKey: accessKeys.application(tenant, id),
    queryFn: ({ signal }) => getApplication(id, signal),
  });

export const identityQuery = (tenant: string, id: string) =>
  queryOptions({
    queryKey: accessKeys.identity(tenant, id),
    queryFn: ({ signal }) => getIdentity(id, signal),
  });

export const secretsQuery = (tenant: string) =>
  queryOptions({ queryKey: accessKeys.secrets(tenant), queryFn: ({ signal }) => listSecrets(signal) });

export const secretQuery = (tenant: string, id: string) =>
  queryOptions({ queryKey: accessKeys.secret(tenant, id), queryFn: ({ signal }) => getSecret(id, signal) });

export const librariesQuery = (tenant: string) =>
  queryOptions({ queryKey: accessKeys.libraries(tenant), queryFn: ({ signal }) => listLibraries(signal) });

export const membersQuery = (tenant: string) =>
  queryOptions({ queryKey: accessKeys.members(tenant), queryFn: ({ signal }) => listMembers(signal) });

export const memberQuery = (tenant: string, id: string) =>
  queryOptions({ queryKey: accessKeys.member(tenant, id), queryFn: ({ signal }) => getMember(id, signal) });

export const memberAuditQuery = (tenant: string, id: string) =>
  queryOptions({
    queryKey: accessKeys.memberAudit(tenant, id),
    queryFn: ({ signal }) => listMemberAuditLogs(id, signal),
  });

export const groupsQuery = (tenant: string) =>
  queryOptions({ queryKey: accessKeys.groups(tenant), queryFn: ({ signal }) => listGroups(signal) });

export const groupQuery = (tenant: string, id: string) =>
  queryOptions({ queryKey: accessKeys.group(tenant, id), queryFn: ({ signal }) => getGroup(id, signal) });

export const identityProvidersQuery = (tenant: string) =>
  queryOptions({
    queryKey: accessKeys.identityProviders(tenant),
    queryFn: ({ signal }) => listIdentityProviders(signal),
  });

export const identityProviderQuery = (tenant: string, id: string) =>
  queryOptions({
    queryKey: accessKeys.identityProvider(tenant, id),
    queryFn: ({ signal }) => getIdentityProvider(id, signal),
  });

/** Assignments of a resource: `GET /assignments?resource_type=&resource_id=` (contract filter). */
export const resourceAssignmentsQuery = (tenant: string, resource: { type: string; id: string }) =>
  queryOptions({
    // Under the key of the tenant assignments: a revocation (which invalidates it) also refreshes this.
    queryKey: [...queryKeys.assignments(tenant), resource.type, resource.id] as const,
    queryFn: ({ signal }) =>
      listAssignments({ resourceType: resource.type, resourceId: resource.id }, signal),
  });

// --- labels and addresses ---------------------------------------------------------

/** Readable name of a user: "First Last", otherwise the login, the address, the id. */
export const memberName = (member: ContractMember): string =>
  [member.firstname, member.lastname].filter((part) => part && part.trim()).join(' ') ||
  member.username ||
  member.email ||
  member.id ||
  '';

/**
 * Redirect URI to declare at an identity provider: the Keycloak adapter takes the provider's
 * `id` as alias (`KeycloakRemoteIdentityProviderRegistryAdapter`).
 */
export const brokerRedirectUri = (oidcBaseUrl: string, realm: string, identityProviderId: string) =>
  `${oidcBaseUrl.replace(/\/+$/u, '')}/realms/${encodeURIComponent(realm)}/broker/${encodeURIComponent(identityProviderId)}/endpoint`;

export type TokenKind = 'agent' | 'api';

export const accessHref = {
  tokens: (tenant: string) => `/${tenant}/tokens`,
  newToken: (tenant: string) => `/${tenant}/tokens/new`,
  token: (tenant: string, kind: TokenKind, id: string) =>
    `/${tenant}/tokens/${kind === 'agent' ? 'agents' : 'api'}/${enc(id)}`,
  secrets: (tenant: string) => `/${tenant}/secrets`,
  secret: (tenant: string, id: string) => `/${tenant}/secrets/${enc(id)}`,
  libraries: (tenant: string) => `/${tenant}/libraries`,
  members: (tenant: string) => `/${tenant}/members`,
  member: (tenant: string, id: string) => `/${tenant}/members/${enc(id)}`,
  groups: (tenant: string) => `/${tenant}/groups`,
  group: (tenant: string, id: string) => `/${tenant}/groups/${enc(id)}`,
  identityProviders: (tenant: string) => `/${tenant}/identity-providers`,
  identityProvider: (tenant: string, id: string) => `/${tenant}/identity-providers/${enc(id)}`,
  projectMembers: (tenant: string, projectId: string) => `/${tenant}/projects/${enc(projectId)}/members`,
};
