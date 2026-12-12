// SPDX-License-Identifier: Apache-2.0
/**
 * Les connexions LIÉES à un job (ADR 0109, 2026-11-05) : `options.connection_bindings`, au plus 16
 * `{connection_id, role, prefix}`. Chaque run reçoit les éléments de la connexion en variables de son
 * conteneur principal, `<prefix><sep><SUFFIXE>` (`sep` = `__` si le préfixe en contient déjà, `_` sinon).
 *
 * Mêmes règles que `ConnectionBindingRules` côté graal-api (400 `JOB_INVALID` qui nomme la liaison) :
 * appliquées avant l'envoi par l'assistant et l'onglet Définition, rejouées par le mock MSW. Ce module
 * n'importe rien : la console, les mocks et le graphe des workflows le lisent.
 */

export const BINDING_ROLES = ['source', 'destination'] as const;
export type BindingRole = (typeof BINDING_ROLES)[number];
export const isBindingRole = (value: unknown): value is BindingRole =>
  typeof value === 'string' && (BINDING_ROLES as readonly string[]).includes(value);

export type ConnectionBinding = { connection_id: string; role: BindingRole; prefix: string };

/** `ConnectionBindingRules.MAX`. */
export const MAX_CONNECTION_BINDINGS = 16;
/** `ConnectionBindingRules.PREFIX_PATTERN`. */
export const BINDING_PREFIX = /^[A-Z][A-Z0-9_]{0,47}$/u;
/** Les préfixes des variables de la plateforme : une liaison ne les prend pas, ni leurs sous-préfixes. */
export const RESERVED_BINDING_PREFIXES = [
  'GRAAL',
  'LOWCODE',
  'OTEL',
  'AWS',
  'KRB5',
  'HADOOP',
  'SPARK',
  'JDK',
  'JAVA',
  'PYTHON',
  'LIQUIBASE',
  'POD',
  'NODE',
  'VIDEO',
] as const;

const DATABASES = ['postgresql', 'mysql', 'mariadb', 'sqlserver', 'oracle'] as const;
/**
 * Les types qu'une liaison sait remettre à un run : les bases, `http`, `s3` et `ecphoria` — la connexion GÉRÉE d'un
 * magasin Ecphoria (`ConnectionBindingRules.supports`, ADR 0109 étendu). Les autres magasins gérés ne se lient pas.
 */
export const BINDABLE_CONNECTION_TYPES = [...DATABASES, 'http', 's3', 'ecphoria'] as const;
export const isBindableConnectionType = (value: unknown): boolean =>
  typeof value === 'string' && (BINDABLE_CONNECTION_TYPES as readonly string[]).includes(value);

/** Ce que porte une variable : en clair dans le Job, au Secret du run (`secretKeyRef`), ou un fichier monté. */
export type BindingVariableKind = 'plain' | 'secret' | 'file';

const DATABASE_SUFFIXES: readonly [string, BindingVariableKind][] = [
  ['TYPE', 'plain'],
  ['ROLE', 'plain'],
  ['HOST', 'plain'],
  ['PORT', 'plain'],
  ['DATABASE', 'plain'],
  ['SCHEMA', 'plain'],
  ['USER', 'plain'],
  ['SSLMODE', 'plain'],
  ['SSLROOTCERT', 'file'],
  ['PASSWORD', 'secret'],
  ['URL', 'secret'],
  ['CREDENTIALS', 'secret'],
  ['JDBC_URL', 'plain'],
];
const HTTP_SUFFIXES: readonly [string, BindingVariableKind][] = [
  ['TYPE', 'plain'],
  ['ROLE', 'plain'],
  ['BASE_URL', 'plain'],
  // la même valeur que BASE_URL, sous le nom que lisent les programmes d'client360 (BOOND_API_URL…)
  ['URL', 'plain'],
  ['USER', 'plain'],
  ['PASSWORD', 'secret'],
  ['TOKEN', 'secret'],
  ['AUTH_HEADER_NAME', 'plain'],
  ['AUTH_HEADER', 'secret'],
];
/**
 * Les modes OAuth d'une connexion `http` (ADR 0112) : le run n'a ni mot de passe ni jeton figé, un jeton
 * est obtenu au lancement. Ce que la liaison pose alors : le jeton et l'en-tête prêts à l'emploi
 * (`TOKEN`, `AUTH_HEADER`, issus du fichier du jeton, jamais d'une valeur de l'objet) et son échéance.
 */
const HTTP_OAUTH_SUFFIXES: readonly [string, BindingVariableKind][] = [
  ['TYPE', 'plain'],
  ['ROLE', 'plain'],
  ['BASE_URL', 'plain'],
  ['AUTH_HEADER_NAME', 'plain'],
  ['TOKEN_URL', 'plain'],
  ['CLIENT_ID', 'plain'],
  ['SCOPE', 'plain'],
  ['TOKEN', 'secret'],
  ['AUTH_HEADER', 'secret'],
  ['TOKEN_EXPIRES_AT', 'plain'],
];
/** Les noms de plus que pose une liaison OAuth (chemins des fichiers du jeton) : réservés, comme les autres. */
const HTTP_OAUTH_RESERVED = ['TOKEN_FILE', 'AUTH_HEADER_FILE'];
export const OAUTH_BINDING_AUTH_TYPES = ['oauth2-client-credentials', 'oauth2-jwt-bearer'] as const;
export const isOAuthAuthType = (authType: string | undefined): boolean =>
  (OAUTH_BINDING_AUTH_TYPES as readonly string[]).includes(authType ?? '');

const S3_SUFFIXES: readonly [string, BindingVariableKind][] = [
  ['TYPE', 'plain'],
  ['ROLE', 'plain'],
  ['ENDPOINT_URL', 'plain'],
  ['BUCKET', 'plain'],
  ['REGION', 'plain'],
  ['PATH', 'plain'],
  ['URL', 'plain'],
  ['ACCESS_KEY_ID', 'secret'],
  ['SECRET_ACCESS_KEY', 'secret'],
];

/**
 * Un magasin Ecphoria : l'URL, la clé (au Secret du run), le locataire (`default`) et, seulement si l'adresse est en
 * https, le certificat. Le rôle est le MODE D'ACCÈS : `source` reçoit la clé en lecture seule (droit
 * `/datastore/read`), `destination` la clé d'écriture (droit `/datastore/edit`) ; la clé d'administration ne se lie jamais.
 */
const ECPHORIA_SUFFIXES: readonly [string, BindingVariableKind][] = [
  ['TYPE', 'plain'],
  ['ROLE', 'plain'],
  ['BASE_URL', 'plain'],
  ['API_KEY', 'secret'],
  ['TENANT', 'plain'],
  ['SSLROOTCERT', 'file'],
];

export const bindingSeparator = (prefix: string): string => (prefix.includes('__') ? '__' : '_');
export const bindingVariable = (prefix: string, suffix: string): string =>
  `${prefix}${bindingSeparator(prefix)}${suffix}`;

/**
 * Tous les noms qu'une liaison de ce type PEUT poser (selon les champs de la connexion, certains restent
 * absents) — `ConnectionBindingRules.names`. Un type non liable : aucun.
 */
export function bindingVariables(
  type: string | undefined,
  prefix: string,
  authType?: string,
): { name: string; kind: BindingVariableKind }[] {
  const suffixes =
    type === 'http'
      ? isOAuthAuthType(authType)
        ? HTTP_OAUTH_SUFFIXES
        : HTTP_SUFFIXES
      : type === 's3'
        ? S3_SUFFIXES
        : type === 'ecphoria'
          ? ECPHORIA_SUFFIXES
          : (DATABASES as readonly string[]).includes(type ?? '')
            ? DATABASE_SUFFIXES
            : [];
  return suffixes.map(([suffix, kind]) => ({ name: bindingVariable(prefix, suffix), kind }));
}

const text = (value: unknown): string => (typeof value === 'string' ? value.trim() : '');

/** Les liaisons d'un `Job.options` (forme du contrat), telles qu'enregistrées ; rien si la clé est absente. */
export function bindingsOf(options: unknown): ConnectionBinding[] {
  const raw = (options as { connection_bindings?: unknown } | null | undefined)?.connection_bindings;
  if (!Array.isArray(raw)) return [];
  return raw
    .filter((item): item is Record<string, unknown> => typeof item === 'object' && item !== null)
    .map((item) => ({
      connection_id: text(item['connection_id']),
      role: isBindingRole(item['role']) ? item['role'] : 'source',
      prefix: text(item['prefix']),
    }));
}

export type BindingProblem =
  | 'tooMany'
  | 'connectionRequired'
  | 'roleInvalid'
  | 'prefixInvalid'
  | 'prefixReserved'
  | 'prefixDuplicate'
  | 'prefixOverlap'
  /** La connexion n'est pas une connexion du projet (la liste du projet est connue). */
  | 'connectionUnknown'
  /** `sftp`, `hdfs`, `hive-metastore`, `trino`, `kafka`, `pulsar` : citables dans `connections`, pas liables. */
  | 'connectionUnsupported'
  /** Base sans hôte, `http` sans `base_url`, `s3` sans `bucket_id`, `ecphoria` sans `data_store_id`. */
  | 'connectionIncomplete'
  /** `options.env` pose déjà une variable de la liaison. */
  | 'envCollision';

export type BindingIssue = {
  /** Rang de la liaison (0 = la première) ; -1 pour la liste entière (`tooMany`). */
  index: number;
  problem: BindingProblem;
  /** Le préfixe ou la variable en cause, pour le message. */
  detail?: string;
};

type KnownConnection = {
  id?: string;
  type?: string;
  host?: string;
  base_url?: string;
  auth_type?: string;
  bucket_id?: string;
  data_store_id?: string;
};

/**
 * Ce qui fait refuser ces liaisons par graal-api, dans l'ordre de `ConnectionBindingRules.validate` puis
 * `check`. `connections` : les connexions du PROJET, quand la liste est chargée (sans elle, seule la forme
 * est jugée ; le serveur reste le juge). `env` : les variables d'environnement du job.
 */
export function connectionBindingProblems(
  bindings: readonly { connection_id?: unknown; role?: unknown; prefix?: unknown }[],
  context: { connections?: readonly KnownConnection[] | undefined; env?: unknown } = {},
): BindingIssue[] {
  const issues: BindingIssue[] = [];
  if (bindings.length > MAX_CONNECTION_BINDINGS) issues.push({ index: -1, problem: 'tooMany' });
  const prefixes: string[] = [];
  const env =
    typeof context.env === 'object' && context.env !== null && !Array.isArray(context.env)
      ? Object.keys(context.env as Record<string, unknown>)
      : [];
  bindings.forEach((binding, index) => {
    const id = text(binding.connection_id);
    const prefix = text(binding.prefix);
    if (!id) {
      issues.push({ index, problem: 'connectionRequired' });
      return;
    }
    if (!isBindingRole(binding.role)) {
      issues.push({ index, problem: 'roleInvalid' });
      return;
    }
    if (!BINDING_PREFIX.test(prefix)) {
      issues.push({ index, problem: 'prefixInvalid', detail: prefix });
      return;
    }
    const reserved = RESERVED_BINDING_PREFIXES.find(
      (item) => prefix === item || prefix.startsWith(`${item}_`),
    );
    if (reserved) {
      issues.push({ index, problem: 'prefixReserved', detail: prefix });
      return;
    }
    const twice = prefixes.find((other) => other === prefix);
    if (twice) {
      issues.push({ index, problem: 'prefixDuplicate', detail: prefix });
      return;
    }
    const overlap = prefixes.find(
      (other) => prefix.startsWith(`${other}_`) || other.startsWith(`${prefix}_`),
    );
    if (overlap) {
      issues.push({ index, problem: 'prefixOverlap', detail: overlap });
      return;
    }
    prefixes.push(prefix);
    if (!context.connections) return;
    const connection = context.connections.find((item) => item.id === id);
    if (!connection) {
      issues.push({ index, problem: 'connectionUnknown' });
      return;
    }
    if (!isBindableConnectionType(connection.type)) {
      issues.push({ index, problem: 'connectionUnsupported', detail: connection.type ?? '' });
      return;
    }
    const missing =
      connection.type === 'http'
        ? !text(connection.base_url)
        : connection.type === 's3'
          ? !text(connection.bucket_id)
          : connection.type === 'ecphoria'
            ? !text(connection.data_store_id)
            : !text(connection.host);
    if (missing) {
      issues.push({ index, problem: 'connectionIncomplete' });
      return;
    }
    const names = [
      ...bindingVariables(connection.type, prefix, connection.auth_type).map((variable) => variable.name),
      ...(connection.type === 'http' && isOAuthAuthType(connection.auth_type)
        ? HTTP_OAUTH_RESERVED.map((suffix) => bindingVariable(prefix, suffix))
        : []),
    ];
    const taken = names.find((name) => env.includes(name));
    if (taken) issues.push({ index, problem: 'envCollision', detail: taken });
  });
  return issues;
}

/**
 * Les jobs qui lient une connexion (« Utilisée par » d'une connexion), calculés sur la LISTE des jobs du
 * projet : une ligne par liaison (un job qui lie deux fois la même connexion, sous deux préfixes, en a deux).
 */
export function jobsBindingConnection<J extends { id?: string; name?: string; options?: unknown }>(
  jobs: readonly J[],
  connectionId: string,
): { job: J; role: BindingRole; prefix: string }[] {
  return jobs.flatMap((job) =>
    bindingsOf(job.options)
      .filter((binding) => binding.connection_id === connectionId)
      .map((binding) => ({ job, role: binding.role, prefix: binding.prefix })),
  );
}
