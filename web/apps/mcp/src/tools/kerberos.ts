// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { JSON_MEDIA, MEDIA } from '../api/media.ts';
import { assertProjectAllowed, defineTool, type ToolContext } from './types.ts';
import { id, items, pick } from './shared.ts';

/**
 * Le KDC Kerberos GÉRÉ du locataire (ADR 0114, addendum du 2026-11-08, ligne « Console, MCP » ; lot KG2e) : deux
 * LECTURES, rien d'autre.
 *
 * **Jamais d'émission pour un agent** : aucun outil n'appelle `POST /kerberos/kdc/me/certificate`
 * (`issueKerberosUserCertificate`), ni ne crée, modifie ou supprime le KDC ou un principal, ni ne télécharge une keytab
 * (`test/contract.test.ts`). Un certificat PKINIT se demande depuis le poste de l'utilisateur, qui garde sa clé privée
 * (`graal kinit`, `web/apps/cli`) ; la keytab d'un service, depuis la console, par un administrateur.
 *
 * `kerberos_client_config` lit `GET /kerberos/kdc/me/client-config` : rien de secret (le realm, l'adresse du KDC,
 * l'autorité PKINIT — l'ancre PUBLIQUE de tout poste —, le `krb5.conf` rendu, le principal de l'appelant). graal-api
 * ne la rend qu'à un HUMAIN du realm du locataire : un jeton d'agent (`client_credentials`, mode Application) reçoit
 * 403, et c'est voulu. Projection stricte, première barrière ; `redactSecrets`, la seconde.
 */

/** Les champs de `KerberosClientConfig` : ce qu'un poste doit savoir, jamais une clé ni un certificat d'utilisateur. */
const CLIENT_CONFIG_FIELDS = ['realm', 'principal', 'kdc', 'proxy_url', 'ca_pem', 'krb5_conf'] as const;
/** Les champs de `ManagedKdc` : jamais l'identifiant du secret scellé de la clé racine. */
const KDC_FIELDS = ['realm', 'state', 'sso_users', 'infrastructure_id', 'host', 'port', 'created'] as const;

/** Des refus nommés par graal-api, expliqués à l'agent (le corps et son `code` sont gardés). */
const CLIENT_CONFIG_HINTS: Record<number, string> = {
  403:
    'Only a HUMAN user of the tenant realm, signed in through the SSO (the console client, or the graal CLI), gets the ' +
    'Kerberos client configuration: an agent token or a platform administrator is refused. Do not retry; tell the user ' +
    'to open the "Kerberos" tab of their profile in the console, or to run `graal login` then `graal kinit`.',
  404: 'The tenant has no managed Kerberos KDC (KERBEROS_KDC_NOT_FOUND): a tenant administrator creates it in the console (Settings > Kerberos).',
  409: 'KERBEROS_SSO_USERS_DISABLED: member tickets through SSO are turned off on the KDC; a tenant administrator turns them on in the console (Settings > Kerberos).',
};
const KDC_HINTS: Record<number, string> = {
  403: 'Reading the managed KDC requires /tenant/admin on the tenant. Do not retry.',
  404: 'The tenant has no managed Kerberos KDC (KERBEROS_KDC_NOT_FOUND): a tenant administrator creates it in the console (Settings > Kerberos).',
};

export async function withHints<T>(call: Promise<T>, hints: Record<number, string>): Promise<T> {
  try {
    return await call;
  } catch (error) {
    const hint = error instanceof ApiError ? hints[error.status] : undefined;
    if (error instanceof ApiError && hint) {
      const body = (typeof error.body === 'object' && error.body !== null ? error.body : {}) as {
        hint?: unknown;
      };
      throw new ApiError(error.status, { ...body, hint: body.hint ?? hint }, error.message);
    }
    throw error;
  }
}

export const kerberosClientConfig = defineTool({
  name: 'kerberos_client_config',
  title: 'Get the Kerberos client configuration of the user',
  description:
    'What a workstation needs to get a ticket of the managed Kerberos KDC of the tenant through the SSO (ADR 0114): ' +
    '`realm`, `principal` (name@REALM of the signed-in user — frozen at their first `graal kinit`; before it, the one ' +
    'they will get), `kdc` (host:88, reachable from inside the cluster only), `proxy_url` (the HTTPS KDC proxy, absent ' +
    'until it exists), `ca_pem` (the PUBLIC PKINIT authority of the realm) and `krb5_conf` (rendered by graal: AES ' +
    'only, TCP only, no DNS; its `@GRAAL_PKINIT_ANCHORS@` is replaced by the absolute path of `ca_pem`). Read-only, ' +
    'creates nothing. Only a HUMAN user of the tenant gets it: an agent token or a platform administrator receives ' +
    'forbidden. No certificate and no ticket are ever issued through this server: the user runs `graal login ' +
    '--url <console> --tenant <tenant>` then `eval "$(graal kinit)"` on their own workstation, which keeps the private key.',
  readOnly: true,
  inputShape: {},
  operations: [
    { method: 'GET', path: '/kerberos/kdc/me/client-config', operationId: 'getKerberosClientConfig' },
  ],
  async run(context) {
    const { data } = await withHints(
      context.api.call<unknown>({
        method: 'GET',
        path: '/kerberos/kdc/me/client-config',
        accept: JSON_MEDIA,
      }),
      CLIENT_CONFIG_HINTS,
    );
    return pick(data, CLIENT_CONFIG_FIELDS);
  },
});

export const kerberosKdcStatus = defineTool({
  name: 'kerberos_kdc_status',
  title: 'Get the managed Kerberos KDC of the tenant',
  description:
    'The managed Kerberos KDC of the tenant (ADR 0114): `realm`, `state` read from the cluster (stopped, starting, ' +
    'running, failed, unknown), `sso_users` (true when members get tickets through their SSO with `graal kinit`), ' +
    '`infrastructure_id`, `host` and `port` (the KDC inside the cluster) and `created`. Requires /tenant/admin. ' +
    'Read-only: creating or deleting the KDC, turning `sso_users` on or off, declaring, rotating or revoking a ' +
    'principal and downloading a keytab are done by a tenant administrator in the console (Settings > Kerberos).',
  readOnly: true,
  inputShape: {},
  operations: [{ method: 'GET', path: '/kerberos/kdc', operationId: 'getManagedKdc' }],
  async run(context) {
    const { data } = await withHints(
      context.api.call<unknown>({ method: 'GET', path: '/kerberos/kdc', accept: JSON_MEDIA }),
      KDC_HINTS,
    );
    const kdc = pick(data, KDC_FIELDS) as Record<string, unknown>;
    // `sso_users` absent veut dire faux (contrat) : l'agent ne doit pas avoir à le deviner.
    return { ...kdc, sso_users: kdc['sso_users'] === true };
  },
});

/*
 * Lot K2 de l'ADR 0114 (2026-11-25, plan K2/K3 §5) : les realms du locataire et les identités Kerberos d'un projet,
 * deux LECTURES. Aucun outil ne déclare, ne modifie ni ne supprime un realm ou une identité (`test/contract.test.ts`) :
 * une identité désigne une keytab ou un mot de passe de service, et ces gestes restent ceux d'un humain, dans la
 * console. Tant que graal-api ne les sert pas, les deux routes répondent 501 `feature_disabled` (raisons
 * `kerberos.realms`, `kerberos.identities`) : l'outil rend ce 501 tel quel, avec un `hint` qui le nomme.
 */

/** Ce qu'un agent lit d'un realm : son nom, ses KDC, ses enctypes, géré ou déclaré. Rien d'autre. */
const REALM_FIELDS = ['id', 'name', 'kdcs', 'enctypes'] as const;
/** Contrat : `enctypes` absent vaut ce couple (AES seul). L'agent n'a pas à le deviner. */
const DEFAULT_ENCTYPES = ['aes256-cts-hmac-sha1-96', 'aes128-cts-hmac-sha1-96'];

/**
 * Ce qu'un agent lit d'une identité. JAMAIS `secret_id`, `infrastructure_id`, `secret_name` ni `secret_key` : ils
 * désignent où vit la clé (un secret de la plateforme, un Secret du cluster du client), ce que l'agent n'a pas à
 * connaître pour choisir une identité. `id` est gardé : c'est la valeur de `kerberos_identity_id` d'une connexion.
 */
const IDENTITY_FIELDS = ['id', 'name', 'principal', 'source', 'kvno', 'expires_at'] as const;

/** Comme la console (plan K2/K3 §4) : « expire bientôt » à moins de 14 jours. */
const EXPIRING_SOON_MS = 14 * 24 * 60 * 60 * 1000;

const REALM_HINTS: Record<number, string> = {
  403: 'Reading the Kerberos realms requires /tenant/admin on the tenant, or /project/edit on at least one of its projects. Do not retry.',
  501:
    'This graal-api does not serve the Kerberos realms yet (feature_disabled, reason kerberos.realms: lot K2 of ADR ' +
    '0114). Not a failure: do not retry. Existing connections keep their own Kerberos fields (list_connections).',
};
const IDENTITY_HINTS: Record<number, string> = {
  403: 'Reading the Kerberos identities of a project requires /project/read on it. Do not retry.',
  404: 'No such project (PROJECT_NOT_FOUND): list_projects gives the projects you can read.',
  501:
    'This graal-api does not serve the Kerberos identities yet (feature_disabled, reason kerberos.identities: lot K2 ' +
    'of ADR 0114). Not a failure: do not retry. Existing connections keep their own Kerberos fields (list_connections).',
};

/** Projet visé : celui demandé, sinon celui de la configuration ; garde de projet avant le réseau. */
function projectOf(context: ToolContext, requested: string | undefined): string {
  const projectId = requested ?? context.tenant.projectId;
  if (!projectId) {
    throw new TypeError(
      '`project_id` is required: a Kerberos identity belongs to a project (see `list_projects`).',
    );
  }
  assertProjectAllowed(context.tenant, projectId);
  return projectId;
}

/** Le realm d'un principal `nom[/instance]@REALM` : ce qui suit le DERNIER `@`. */
function realmOf(principal: unknown): string | null {
  if (typeof principal !== 'string') return null;
  const at = principal.lastIndexOf('@');
  return at > 0 && at < principal.length - 1 ? principal.slice(at + 1) : null;
}

/** L'état d'une identité d'après son expiration DÉCLARÉE (graal ne l'applique pas : affichage seulement). */
export function identityState(
  expiresAt: unknown,
  now: number = Date.now(),
): 'valid' | 'expiring_soon' | 'expired' | 'no_expiry_declared' {
  const at = typeof expiresAt === 'string' ? Date.parse(expiresAt) : Number.NaN;
  if (Number.isNaN(at)) return 'no_expiry_declared';
  if (at <= now) return 'expired';
  return at - now < EXPIRING_SOON_MS ? 'expiring_soon' : 'valid';
}

export const listKerberosRealms = defineTool({
  name: 'list_kerberos_realms',
  title: 'List the Kerberos realms of the tenant',
  description:
    'The Kerberos realms of the tenant (ADR 0114, lot K2): `name`, `kdcs` (host:port, reached over TCP), `enctypes` ' +
    '(AES only) and `managed` (true for the realm of the managed KDC, a read-only projection; false for a realm the ' +
    'tenant declared, such as its Active Directory). Requires /tenant/admin, or /project/edit on at least one project. ' +
    'Read-only: declaring, changing or deleting a realm is done by a tenant administrator in the console. Until this ' +
    'graal-api serves the realms, the answer is feature_disabled (501): do not retry.',
  readOnly: true,
  inputShape: {},
  operations: [{ method: 'GET', path: '/kerberos/realms', operationId: 'findKerberosRealms' }],
  async run(context) {
    const { data } = await withHints(
      context.api.call<unknown>({ method: 'GET', path: '/kerberos/realms', accept: MEDIA.kerberosRealm }),
      REALM_HINTS,
    );
    const realms = items<unknown>(data).items.map((realm) => {
      const out = pick(realm, REALM_FIELDS) as Record<string, unknown>;
      const enctypes =
        Array.isArray(out['enctypes']) && out['enctypes'].length > 0 ? out['enctypes'] : DEFAULT_ENCTYPES;
      // `managed` absent veut dire déclaré (contrat).
      return { ...out, enctypes, managed: (realm as { managed?: unknown } | null)?.managed === true };
    });
    return { total: realms.length, realms };
  },
});

export const listKerberosIdentities = defineTool({
  name: 'list_kerberos_identities',
  title: 'List the Kerberos identities of a project',
  description:
    'The Kerberos identities of a project (ADR 0114, lot K2), that a data connection designates by ' +
    '`kerberos_identity_id` (create_connection): `id`, `name`, `principal`, `realm` (taken from the principal), ' +
    '`source` (keytab, password, cluster-secret or managed), `kvno`, `expires_at` (declared, not enforced) and ' +
    '`state` (valid, expiring_soon under 14 days, expired, no_expiry_declared). Never where the key lives: no secret ' +
    'id, no cluster Secret. Requires /project/read. Read-only: creating, changing or deleting an identity is done ' +
    'in the console. Until this graal-api serves the identities, the answer is feature_disabled (501): do not retry.',
  readOnly: true,
  inputShape: {
    project_id: id(
      'Project id. Omitted: the project the server is restricted to (GRAAL_MCP_PROJECT_ID).',
    ).optional(),
  },
  operations: [
    {
      method: 'GET',
      path: '/projects/{projectId}/kerberos-identities',
      operationId: 'findKerberosIdentities',
    },
  ],
  async run(context, args) {
    const projectId = projectOf(context, args.project_id);
    const { data } = await withHints(
      context.api.call<unknown>({
        method: 'GET',
        path: `/projects/${encodeURIComponent(projectId)}/kerberos-identities`,
        accept: MEDIA.kerberosIdentity,
      }),
      IDENTITY_HINTS,
    );
    const now = Date.now();
    const identities = items<unknown>(data).items.map((identity) => {
      const out = pick(identity, IDENTITY_FIELDS) as Record<string, unknown>;
      return {
        id: out['id'] ?? null,
        name: out['name'] ?? null,
        principal: out['principal'] ?? null,
        realm: realmOf(out['principal']),
        source: out['source'] ?? null,
        kvno: out['kvno'] ?? null,
        expires_at: out['expires_at'] ?? null,
        state: identityState(out['expires_at'], now),
      };
    });
    return { project_id: projectId, total: identities.length, identities };
  },
});

export const kerberosReadTools = [
  kerberosKdcStatus,
  kerberosClientConfig,
  listKerberosRealms,
  listKerberosIdentities,
];
