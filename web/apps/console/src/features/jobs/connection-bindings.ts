// SPDX-License-Identifier: Apache-2.0
/**
 * The connections BOUND to a job (ADR 0109, 2026-11-05): `options.connection_bindings`, at most 16
 * `{connection_id, role, prefix}`. Each run receives the connection's elements as variables of its
 * main container, `<prefix><sep><SUFFIX>` (`sep` = `__` if the prefix already contains one, `_` otherwise).
 *
 * Same rules as `ConnectionBindingRules` on the graal-api side (400 `JOB_INVALID` naming the binding):
 * applied before sending by the wizard and the Definition tab, replayed by the MSW mock. This module
 * imports nothing: the console, the mocks and the workflow graph read it.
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
/** The prefixes of the platform variables: a binding does not take them, nor their sub-prefixes. */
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

// `module` (ADR 0140): a database kind an add-on module declares.
const DATABASES = ['postgresql', 'mysql', 'mariadb', 'sqlserver', 'oracle', 'module'] as const;
/** No address of a made-up scheme for a declared kind: the JDBC address alone. */
const NOT_FOR_MODULE: readonly string[] = ['URL', 'CREDENTIALS'];
/**
 * The types a binding can hand to a run: databases, `http`, `s3` and `ecphoria` — the MANAGED connection of an
 * Ecphoria store (`ConnectionBindingRules.supports`, extended ADR 0109). The other managed stores cannot be bound.
 */
export const BINDABLE_CONNECTION_TYPES = [...DATABASES, 'http', 's3', 'ecphoria'] as const;
export const isBindableConnectionType = (value: unknown): boolean =>
  typeof value === 'string' && (BINDABLE_CONNECTION_TYPES as readonly string[]).includes(value);

/** What a variable carries: in clear in the Job, in the run's Secret (`secretKeyRef`), or a mounted file. */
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
  // the same value as BASE_URL, under the name client360's programs read (BOOND_API_URL…)
  ['URL', 'plain'],
  ['USER', 'plain'],
  ['PASSWORD', 'secret'],
  ['TOKEN', 'secret'],
  ['AUTH_HEADER_NAME', 'plain'],
  ['AUTH_HEADER', 'secret'],
];
/**
 * The OAuth modes of an `http` connection (ADR 0112): the run has neither password nor fixed token, a token
 * is obtained at launch. What the binding then sets: the ready-to-use token and header
 * (`TOKEN`, `AUTH_HEADER`, taken from the token file, never from a value of the object) and its expiry.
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
/** The extra names an OAuth binding sets (paths of the token files): reserved, like the others. */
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
 * An Ecphoria store: the URL, the key (in the run's Secret), the tenant (`default`) and, only if the address is
 * https, the certificate. The role is the ACCESS MODE: `source` receives the read-only key (permission
 * `/datastore/read`), `destination` the write key (permission `/datastore/edit`); the administration key is never
 * bound.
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
 * All the names a binding of this type CAN set (depending on the connection's fields, some stay
 * absent) — `ConnectionBindingRules.names`. A non-bindable type: none.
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
  return suffixes
    .filter(([suffix]) => type !== 'module' || !NOT_FOR_MODULE.includes(suffix))
    .map(([suffix, kind]) => ({ name: bindingVariable(prefix, suffix), kind }));
}

const text = (value: unknown): string => (typeof value === 'string' ? value.trim() : '');

/** The bindings of a `Job.options` (contract shape), as saved; nothing if the key is absent. */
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
  /** The connection is not a connection of the project (the project's list is known). */
  | 'connectionUnknown'
  /** `sftp`, `hdfs`, `hive-metastore`, `trino`, `kafka`, `pulsar`: citable in `connections`, not bindable. */
  | 'connectionUnsupported'
  /**
   * Database without host, `http` without `base_url`, `s3` without `bucket_id`, `ecphoria` without
   * `data_store_id`.
   */
  | 'connectionIncomplete'
  /** `options.env` already sets a variable of the binding. */
  | 'envCollision';

export type BindingIssue = {
  /** Rank of the binding (0 = the first); -1 for the whole list (`tooMany`). */
  index: number;
  problem: BindingProblem;
  /** The prefix or variable at fault, for the message. */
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
 * What makes graal-api reject these bindings, in the order of `ConnectionBindingRules.validate` then
 * `check`. `connections`: the PROJECT's connections, when the list is loaded (without it, only the shape
 * is judged; the server remains the judge). `env`: the job's environment variables.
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
 * The jobs that bind a connection ("Used by" of a connection), computed on the project's job
 * LIST: one line per binding (a job that binds the same connection twice, under two prefixes, has two).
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
