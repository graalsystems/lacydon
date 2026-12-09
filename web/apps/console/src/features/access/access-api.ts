// SPDX-License-Identifier: Apache-2.0
import { apiFetch, type JsonPatchOperation } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';
import { listAssignments, type ContractAuditLog, type ContractIdentity } from '@/api/contract';
import { queryKeys } from '@/api/queries';
import { redact, redactAll } from '@/api/redact';
import type { DownloadSource } from '@/features/data/file-preview/capped-read';

/**
 * Aire **Accès et gouvernance** (lot L4) — opérations des tags `application`, `identity`, `secret`,
 * `library`, `user`, `group` et `identity-provider` de `merged.yaml`.
 *
 * TODO client généré : aucune de ces opérations n'est dans le client de la console
 * (`src/api/contract.ts`), et `web/packages/api` est régénéré depuis `backend/protocol` par C7.
 * Ces appels typés locaux disparaissent au profit du client orval quand il sera là.
 *
 * **Une valeur secrète ne sort jamais de ce module.** Le backend en renvoie plusieurs en lecture,
 * et ce n'est pas un détail (lecture du code, revue du 27/09) :
 *   - `GET /applications[/{id}]` rendait `remote_application_secret` EN CLAIR à chaque lecture
 *     (`KeycloakRemoteApplicationRegistryAdapter#enrichApplicationFromRemoteData`, supprimé le
 *     2026-10-06 par SEC-10 : le secret n'est plus rendu qu'à la création) ;
 *   - `GET /secrets/{id}` rend `data` OUVERT (`SecretManager#findSecretById` → `open`), la liste
 *     rend la valeur scellée, `PATCH` rend le clair ;
 *   - `GET /identities[/{id}]` rend `secret` ouvert à un administrateur (`Views.Internal`) ;
 *   - `GET /identity-providers[/{id}]` rend `client_secret` tel qu'il est en base, non scellé
 *     (revue RT-17) ;
 *   - `User.password` vaut `***************` en lecture (`UserManager#anon`), mais pas dans les
 *     lignes de `GET /assignments` (`RoleManager#principalOf` lit la table sans `anon`).
 * Chaque lecture passe donc par `redact` AVANT d'entrer dans le cache de TanStack Query : la valeur
 * n'atteint ni un composant, ni les outils de développement, ni une capture. Les deux seules
 * exceptions sont les réponses de CRÉATION d'un jeton, dont le secret est rendu une fois
 * (`CreatedToken`), et jamais mis en cache.
 */

// --- formes du contrat (sans leurs valeurs secrètes) -----------------------------

/** `Application` : jeton API personnel, client Keycloak `client_credentials` dont l'id est `id`. */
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

/** `Secret` sans `data` : la valeur se saisit, se remplace, ne se relit pas. */
export type ContractSecret = {
  id?: string;
  name?: string;
  description?: string;
  created?: string;
  updated?: string;
  labels?: Record<string, string>;
  metadata?: Record<string, unknown>;
};

/** `BlobMetadata` d'une librairie : `key` est l'identifiant (un UUID au backend). */
export type ContractLibrary = {
  key?: string;
  /** Chaîne au contrat, nombre au backend (`BlobMetadata.java` : `Long size`). */
  size?: string | number;
  filename?: string | null;
  last_modified?: string;
  content_type?: string;
};

/** `User` sans `password`. */
export type ContractMember = {
  id?: string;
  /** Le `sub` Keycloak (`User.remote_user_id`) : un principal Kerberos d'utilisateur y est figé (ADR 0114). */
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

/** `IdentityProvider` sans `client_secret`. `type` = le fournisseur Keycloak (`microsoft`, `google`…). */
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

/** Ce que rend la création d'un jeton : l'identité, et son secret — une seule fois. */
export type CreatedToken<T> = { resource: T; clientId: string; secret: string | undefined };

// --- caviardage : `src/api/redact.ts` ---------------------------------------------

const enc = encodeURIComponent;
const text = (value: unknown) => (typeof value === 'string' ? value : undefined);

// --- jetons : Applications (jetons API personnels) -------------------------------

export const listApplications = (signal?: AbortSignal) =>
  apiFetch<ContractApplication[]>({ url: '/applications', method: 'GET', signal }).then(redactAll);

export const getApplication = (applicationId: string, signal?: AbortSignal) =>
  apiFetch<ContractApplication>({ url: `/applications/${enc(applicationId)}`, method: 'GET', signal }).then(
    redact,
  );

/**
 * `POST /applications`. Le client Keycloak a pour `clientId` l'`id` de l'Application
 * (`KeycloakRemoteApplicationRegistryAdapter#mapToClientRepresentation`) ; son secret est
 * `remote_application_secret`. Il est rendu à l'appelant, jamais au cache.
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

// --- jetons : Identités (jetons d'agent, droits par affectation seulement) --------

export const getIdentity = (identityId: string, signal?: AbortSignal) =>
  apiFetch<ContractIdentity>({ url: `/identities/${enc(identityId)}`, method: 'GET', signal }).then(redact);

/**
 * `POST /identities`. Le backend force `type: 'internal'` (`IdentityManager#createIdentity`) ; le
 * `clientId` Keycloak est l'`id` de l'identité, son secret est rendu en clair UNE fois (`secret`).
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

/** `GET /secrets` — tableau nu, filtré par `/secret/read` côté backend. */
export const listSecrets = (signal?: AbortSignal) =>
  apiFetch<ContractSecret[]>({ url: '/secrets', method: 'GET', signal }).then(redactAll);

/** `GET /secrets/{id}` — JAMAIS avec `?data` (`findSecretDataById`) : la console ne relit pas une valeur. */
export const getSecret = (secretId: string, signal?: AbortSignal) =>
  apiFetch<ContractSecret>({ url: `/secrets/${enc(secretId)}`, method: 'GET', signal }).then(redact);

export const createSecret = (input: {
  name: string;
  description?: string;
  data: string;
  labels?: Record<string, string>;
}) =>
  apiFetch<ContractSecret>({ url: '/secrets', method: 'POST', data: input, resource: 'secret' }).then(redact);

/** Édition ET remplacement de la valeur (`replace /data`) : la réponse porte le clair, caviardé ici. */
export const patchSecret = (secretId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractSecret>({ url: `/secrets/${enc(secretId)}`, method: 'PATCH', data: operations }).then(
    redact,
  );

export const deleteSecret = (secretId: string) =>
  apiFetch<void>({ url: `/secrets/${enc(secretId)}`, method: 'DELETE' });

// --- librairies ------------------------------------------------------------------

/** `GET /libraries` — `BlobMetadata[]`, sans pagination au contrat. */
export const listLibraries = (signal?: AbortSignal) =>
  apiFetch<ContractLibrary[]>({ url: '/libraries', method: 'GET', signal });

/**
 * `POST /libraries`, multipart : une pièce `filename` par fichier (`uploadLibrary`). Le routeur
 * exige `Content-Type: multipart/form-data` (posé par le navigateur avec sa frontière) et un
 * `Accept` compatible `blobmetadata+json` — l'`application/*+json` par défaut du client l'est.
 * Réponse : 201 et les `BlobMetadata` des fichiers déposés.
 */
export const uploadLibraries = (files: readonly File[]) => {
  const form = new FormData();
  for (const file of files) form.append('filename', file, file.name);
  return apiFetch<ContractLibrary[]>({ url: '/libraries', method: 'POST', body: form });
};

/**
 * `GET /libraries/{id}` (`downloadLibrary`) — le binaire. Sans `?metadata`, le routeur ne prend pas
 * la route des métadonnées (`accept(blobmetadata+json)` ET `metadata` dans la query).
 */
export const downloadLibrary = (libraryId: string) =>
  apiFetch<Blob>({ url: `/libraries/${enc(libraryId)}`, method: 'GET', responseType: 'blob' });

/** La même requête que {@link downloadLibrary}, décrite pour l'aperçu (lecture plafonnée, `capped-read.ts`). */
export const librarySource = (libraryId: string): DownloadSource => ({ url: `/libraries/${enc(libraryId)}` });

export const deleteLibrary = (libraryId: string) =>
  apiFetch<void>({ url: `/libraries/${enc(libraryId)}`, method: 'DELETE' });

// --- utilisateurs ----------------------------------------------------------------

export const listMembers = (signal?: AbortSignal) =>
  apiFetch<ContractMember[]>({ url: '/users', method: 'GET', signal }).then(redactAll);

export const getMember = (userId: string, signal?: AbortSignal) =>
  apiFetch<ContractMember>({ url: `/users/${enc(userId)}`, method: 'GET', signal }).then(redact);

/**
 * `POST /users` — le routeur exige `Content-Type: …user+json` exact. Le mot de passe initial part
 * ici et nulle part ailleurs ; Keycloak le détient ensuite (`KeycloakRemoteUserRegistryAdapter`).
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

/** `GET /users/{id}/auditlogs` — les connexions de cet utilisateur (même forme que `/auditlogs`). */
export const listMemberAuditLogs = (userId: string, signal?: AbortSignal) =>
  apiFetch<ContractAuditLog[]>({ url: `/users/${enc(userId)}/auditlogs`, method: 'GET', signal }).then(
    (logs) => (logs ?? []).map((log) => ({ ...log, ...(log.user ? { user: redact(log.user) } : {}) })),
  );

// --- groupes ---------------------------------------------------------------------

export const listGroups = (signal?: AbortSignal) =>
  apiFetch<ContractGroup[]>({ url: '/groups', method: 'GET', signal });

export const getGroup = (groupId: string, signal?: AbortSignal) =>
  apiFetch<ContractGroup>({ url: `/groups/${enc(groupId)}`, method: 'GET', signal });

export const createGroup = (input: { name: string; description?: string }) =>
  apiFetch<ContractGroup>({ url: '/groups', method: 'POST', data: input, resource: 'group' });

export const deleteGroup = (groupId: string) =>
  apiFetch<void>({ url: `/groups/${enc(groupId)}`, method: 'DELETE' });

// --- fournisseurs d'identité -----------------------------------------------------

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
  /** L'identifiant client OIDC, ou le DN de liaison d'un annuaire ; absent pour SAML. */
  client_id?: string;
  /** Écriture seule : le secret client, ou le mot de passe de liaison. */
  client_secret?: string;
  description?: string;
  /** F8.8 : la configuration du type, sous les clés exactes du backend. */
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

// --- requêtes --------------------------------------------------------------------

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

/** Affectations d'une ressource : `GET /assignments?resource_type=&resource_id=` (filtre du contrat). */
export const resourceAssignmentsQuery = (tenant: string, resource: { type: string; id: string }) =>
  queryOptions({
    // Sous la clé des affectations du tenant : une révocation (qui l'invalide) rafraîchit aussi ceci.
    queryKey: [...queryKeys.assignments(tenant), resource.type, resource.id] as const,
    queryFn: ({ signal }) =>
      listAssignments({ resourceType: resource.type, resourceId: resource.id }, signal),
  });

// --- libellés et adresses ---------------------------------------------------------

/** Nom lisible d'un utilisateur : « Prénom Nom », sinon l'identifiant, l'adresse, l'id. */
export const memberName = (member: ContractMember): string =>
  [member.firstname, member.lastname].filter((part) => part && part.trim()).join(' ') ||
  member.username ||
  member.email ||
  member.id ||
  '';

/**
 * URI de redirection à déclarer chez un fournisseur d'identité : l'adaptateur Keycloak prend l'`id`
 * du fournisseur comme alias (`KeycloakRemoteIdentityProviderRegistryAdapter`).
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
