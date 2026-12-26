// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { FieldOption, FieldSpec, FormValues } from '@/components/patterns';
import { SECRET_NAME } from '@/features/access/access-forms';
import { encodeSecretValue } from '@/features/access/secret-encoding';
import {
  API_HOST_LABEL,
  AUTH_TYPES,
  BUCKET_SECRET_LABEL,
  CONNECTION_TYPES,
  HIVE_VERSIONS,
  connectionDestination,
  defaultPort,
  HOST_LABEL,
  isDatabaseType,
  isModuleType,
  kindPort,
  MODULE_TYPE,
  moduleChoice,
  type ConnectionKind,
  KEYTAB_LABEL,
  OAUTH_AUTH_TYPES,
  PROJECT_LABEL,
  SSL_MODES,
  type ConnectionInput,
  type ConnectionType,
  type ContractConnection,
} from './connection-api';
import {
  builtinPortHelp,
  described,
  kindFields,
  kindNote,
  kindPortHelp,
  kindSslOptions,
} from './kind-fields';
import { keepingCurrent } from '@/components/patterns';

/**
 * Forms of data connections (lot L07): creation (fields that change with the type),
 * definition (JSON Patch). Pure, tested by `connection-forms.test.ts`, and replayed by the
 * contract test of the mocks (`handlers.contract.l07.ts`): what the console sends is validated against
 * `merged.yaml`.
 *
 * The secret: one either CHOOSES one of the project (labels `graal.systems/project` = the project and
 * `lowcode-host` = the destination — otherwise the backend rejects with `CONNECTION_SECRET`), or CREATES it
 * here with these two labels (`POST /secrets`, like the secrets screen). The typed value is sent
 * once in `POST /secrets`, encoded in base64 because the platform opens it; the connection only
 * carries its id.
 */
export type SecretChoice = {
  id: string;
  name: string;
  host?: string | undefined;
  /** `lowcode-api-host` (ADR 0112): the host of `base_url`, also required for an OAuth mode. */
  apiHost?: string | undefined;
  keytab?: boolean;
};
export type ConnectionCatalogs = {
  buckets: FieldOption[];
  secrets: SecretChoice[];
  /** ADR 0114, K2: the project's Kerberos identities (name, principal). Absent: none. */
  identities?: FieldOption[];
  /** The identities are not served (501) or not readable: only the old mode remains. */
  identitiesUnavailable?: boolean;
  /** ADR 0114, K3b: the identities with delegation tokens (`cluster-secret`, `delegation-token`) — `hdfs` only. */
  tokenIdentities?: readonly string[];
  /** ADR 0140: the database kinds of the add-on modules. */
  kinds?: readonly ConnectionKind[];
};

export const SECRET_MODES = ['none', 'existing', 'new'] as const;
export type SecretMode = (typeof SECRET_MODES)[number];
/** Value of the "encryption" selector that sends nothing: the driver's default. */
export const SSL_DEFAULT = 'default';
/** Value of the "Hive version" selector that sends nothing: Spark's built-in client. */
export const HIVE_VERSION_DEFAULT = 'default';
/** Value of the "Kerberos identity" selector that sends nothing: simple authentication. */
export const IDENTITY_NONE = 'none';

/** Name of a connection: it serves as a reference in DAGs and logs. */
export const CONNECTION_NAME = /^[a-z0-9][a-z0-9_-]{0,62}$/u;
const BASE_URL = /^https?:\/\/[^/\s?#]+$/u;
/** The backend rules (`DataConnections`, ADR 0112), reproduced before sending. */
const BASE_URL_HTTPS = /^https:\/\/[^/\s?#]+$/u;
export const TOKEN_URL =
  /^https:\/\/[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?(?::[1-9][0-9]{0,4})?(?:\/[A-Za-z0-9._~!$&'()*+,;=:@%/-]{0,1024})?$/u;
export const OAUTH_ID = /^[\x21-\x7E]{1,255}$/u;
export const SCOPE_TOKEN = /^[\x21\x23-\x5B\x5D-\x7E]+$/u;
export const MAX_SCOPE = 1024;
const PORT_MAX = 65_535;
/** A Kerberos principal (`name[/instance]@REALM`), the backend rule (`DataConnections.PRINCIPAL`). */
export const KERBEROS_PRINCIPAL = /^[A-Za-z0-9._-]{1,64}(\/[A-Za-z0-9._-]{1,253})?@[A-Za-z0-9.-]{1,253}$/u;
const HOST_PORT = /^[A-Za-z0-9.-]{1,253}(:\d{1,5})?$/u;
const MAX_KDCS = 5;
const MAX_DATANODES = 64;

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');
const raw = (value: unknown) => (typeof value === 'string' ? value : '');
const typeOf = (values: Record<string, unknown>): ConnectionType | undefined =>
  isModuleType(values['type']) ? MODULE_TYPE : CONNECTION_TYPES.find((type) => type === values['type']);

/** The declared kind the form designates: `module:<id>` at creation, `kind` on a connection being edited. */
export const declaredKind = (
  values: Record<string, unknown>,
  kinds: readonly ConnectionKind[] = [],
): ConnectionKind | undefined => kinds.find((kind) => moduleChoice(kind.id) === values['type']);
/** A list typed as text (commas, spaces or line breaks), without duplicates. */
export const hostList = (value: unknown): string[] => [
  ...new Set(
    text(value)
      .split(/[\s,]+/u)
      .filter((entry) => entry !== ''),
  ),
];
/**
 * The types that authenticate with Kerberos (ADR 0105, 0106; Kafka: ADR 0114). Kafka is ONLY declared with
 * Kerberos (SASL GSSAPI).
 */
export const KERBEROS_TYPES: readonly ConnectionType[] = ['hdfs', 'hive-metastore', 'kafka'];
export const usesKerberos = (values: Record<string, unknown>) => {
  const type = typeOf(values);
  return type !== undefined && KERBEROS_TYPES.includes(type);
};
/**
 * The OLD mode (ADR 0114, K2: `kerberos_principal`, `kerberos_kdcs`, `kerberos_managed` deprecated, accepted
 * throughout v1): principal, KDC and keytab on the connection, folded under "Old mode". Otherwise, the
 * "Kerberos identity" selector (`kerberos_identity_id`).
 */
export const usesLegacyKerberos = (values: Record<string, unknown>) =>
  usesKerberos(values) && values['kerberosLegacy'] === true;
export const usesIdentity = (values: Record<string, unknown>) =>
  usesKerberos(values) && values['kerberosLegacy'] !== true;
/** The chosen identity (`kerberos_identity_id`), or nothing. */
export const chosenIdentity = (values: Record<string, unknown>) => {
  const identity = text(values['kerberosIdentity']);
  return usesIdentity(values) && identity !== '' && identity !== IDENTITY_NONE ? identity : undefined;
};
/** Old mode with a typed principal: KDC and keytab required (ADR 0105, lot H1; Hive metastore, ADR 0106). */
export const isLegacyKerberized = (values: Record<string, unknown>) =>
  usesLegacyKerberos(values) && text(values['kerberosPrincipal']) !== '';
/** A kerberized connection: a chosen identity, or the old mode (typed principal, or managed KDC). */
export const isKerberized = (values: Record<string, unknown>) =>
  chosenIdentity(values) !== undefined ||
  isLegacyKerberized(values) ||
  (usesLegacyKerberos(values) && values['kerberosManaged'] === true);

/** An `http` connection in OAuth mode (ADR 0112): the token is obtained by the run. */
export const isOAuth = (values: Record<string, unknown>) =>
  typeOf(values) === 'http' && OAUTH_AUTH_TYPES.some((mode) => mode === values['authType']);
export const isJwtBearer = (values: Record<string, unknown>) =>
  typeOf(values) === 'http' && values['authType'] === 'oauth2-jwt-bearer';

/** The fields a type shows. */
export const usesHost = (type: unknown) =>
  isDatabaseType(type) || type === 'sftp' || type === 'hdfs' || type === 'hive-metastore' || type === 'kafka';
/** Neither user nor path: the Hive metastore and the Kafka broker. */
const NO_PATH_TYPES: readonly string[] = ['hive-metastore', 'kafka'];
export const usesSecret = (values: Record<string, unknown>) => {
  const type = typeOf(values);
  if (!type || type === 's3') return false;
  if (type === 'http') return values['authType'] !== undefined && values['authType'] !== 'none';
  // hdfs, Hive metastore, Kafka: a secret only in the OLD Kerberos mode (the keytab); an identity carries its
  // own, and without Kerberos, none.
  if (KERBEROS_TYPES.includes(type)) return isLegacyKerberized(values);
  return true;
};

/** The destination (`host:port`) of the form values: the expected `lowcode-host` label. */
export function formDestination(
  values: Record<string, unknown>,
  kinds: readonly ConnectionKind[] = [],
): string | undefined {
  const port = typeof values['port'] === 'number' ? values['port'] : undefined;
  return connectionDestination({
    type: typeOf(values),
    host: text(values['host']) || undefined,
    port: port ?? kindPort(declaredKind(values, kinds), values['sslMode']),
    base_url: text(values['baseUrl']) || undefined,
  });
}

/**
 * The two hosts an OAuth secret binds (ADR 0112): `token` (host of `token_url`, label `lowcode-host`,
 * where the client secret or assertion is sent) and `api` (host of `base_url`, label `lowcode-api-host`, where
 * the obtained token is sent).
 */
export function oauthDestinations(values: Record<string, unknown>): { token?: string; api?: string } {
  const token = connectionDestination({ type: 'http', base_url: text(values['tokenUrl']) || undefined });
  const api = formDestination(values);
  return { ...(token ? { token } : {}), ...(api ? { api } : {}) };
}

/** The secrets OFFERED: those of the project, never a bucket secret. */
export function secretChoices(
  secrets: { id?: string; name?: string; labels?: Record<string, string> }[],
  projectId: string,
): SecretChoice[] {
  return secrets
    .filter((secret): secret is typeof secret & { id: string } => Boolean(secret.id))
    .filter((secret) => !secret.labels?.[BUCKET_SECRET_LABEL])
    .filter((secret) => secret.labels?.[PROJECT_LABEL] === projectId)
    .map((secret) => ({
      id: secret.id,
      name: secret.name ?? secret.id,
      host: secret.labels?.[HOST_LABEL],
      apiHost: secret.labels?.[API_HOST_LABEL],
      keytab: secret.labels?.[KEYTAB_LABEL] === 'true',
    }));
}

const optionalPort = z
  .unknown()
  .optional()
  .refine(
    (value) =>
      value === undefined ||
      value === null ||
      (typeof value === 'number' && Number.isInteger(value) && value >= 1 && value <= PORT_MAX),
    'invalid',
  );

/**
 * Creation or definition schema. The rules that depend on the type are set by
 * `superRefine`, each on ITS field (the pattern displays the error under the control).
 */
export function connectionSchema(
  t: TFunction,
  catalogs: ConnectionCatalogs,
  mode: 'create' | 'edit',
  current?: string,
) {
  return z
    .looseObject({
      name: keepingCurrent(
        current,
        z
          .custom<string>((value) => text(value) !== '', 'required')
          .refine((value) => CONNECTION_NAME.test(text(value)), t('connections.errors.name')),
      ),
      description: z.unknown().optional(),
      type: z.custom<string>(
        (value) => typeof value === 'string' && typeOf({ type: value }) !== undefined,
        'required',
      ),
      port: optionalPort,
      rpcPort: optionalPort,
    })
    .superRefine((values, context) => {
      const type = typeOf(values);
      const issue = (path: string, message: string) =>
        context.addIssue({ code: 'custom', path: [path], message });
      if (usesHost(type) && !text(values['host'])) issue('host', 'required');
      const kind = declaredKind(values, catalogs.kinds);
      if (kind) {
        if (kind.database === 'required' && !text(values['database'])) issue('database', 'required');
        const mode = values['sslMode'];
        const modes = (kind.ssl_modes ?? []).map((entry) => entry.mode);
        if (mode !== SSL_DEFAULT && !modes.some((known) => known === mode))
          issue('sslMode', t('connections.errors.kindSslMode', { modes: modes.join(', ') }));
      }
      if (type === 'http') {
        if (!text(values['baseUrl'])) issue('baseUrl', 'required');
        else if (!BASE_URL.test(text(values['baseUrl']))) issue('baseUrl', t('connections.errors.baseUrl'));
        if (values['authType'] === 'header' && !text(values['authHeader'])) issue('authHeader', 'required');
      }
      if (isOAuth(values)) oauthIssues(t, values, issue);
      if (type === 's3' && !catalogs.buckets.some((bucket) => bucket.value === values['bucket']))
        issue('bucket', 'required');
      if (type === 'hdfs') {
        const datanodes = hostList(values['datanodes']);
        if (datanodes.length > MAX_DATANODES || datanodes.some((host) => !HOST_PORT.test(host)))
          issue('datanodes', t('connections.errors.hosts', { max: MAX_DATANODES }));
      }
      if (usesIdentity(values)) {
        const identity = text(values['kerberosIdentity']);
        if (identity !== '' && identity !== IDENTITY_NONE) {
          if (!(catalogs.identities ?? []).some((option) => option.value === identity))
            issue('kerberosIdentity', 'required');
          else if (type !== 'hdfs' && (catalogs.tokenIdentities ?? []).includes(identity))
            issue('kerberosIdentity', t('kerberosK2.connection.identityTokensHdfsOnly'));
        } else if (type === 'kafka') issue('kerberosIdentity', t('kerberosK2.connection.identityKafkaHelp'));
      }
      if (type === 'kafka' && usesLegacyKerberos(values) && !isKerberized(values))
        issue('kerberosPrincipal', 'required');
      if (isKerberized(values)) {
        const service = text(values['kerberosServicePrincipal']);
        if (service !== '' && !KERBEROS_PRINCIPAL.test(service))
          issue('kerberosServicePrincipal', t('connections.errors.principal'));
      }
      if (isLegacyKerberized(values)) {
        if (!KERBEROS_PRINCIPAL.test(text(values['kerberosPrincipal'])))
          issue('kerberosPrincipal', t('connections.errors.principal'));
        const kdcs = hostList(values['kerberosKdcs']);
        if (kdcs.length === 0) issue('kerberosKdcs', 'required');
        else if (kdcs.length > MAX_KDCS || kdcs.some((host) => !HOST_PORT.test(host)))
          issue('kerberosKdcs', t('connections.errors.hosts', { max: MAX_KDCS }));
      }
      if (!usesSecret(values)) return;
      const secretMode = values['secretMode'];
      const oauth = isOAuth(values);
      const destinations = oauthDestinations(values);
      // An OAuth mode binds the secret to the token endpoint's host; `lowcode-api-host` carries that of the API.
      const destination = oauth ? destinations.token : formDestination(values, catalogs.kinds);
      if (secretMode === 'existing') {
        const chosen = catalogs.secrets.find((secret) => secret.id === values['secretId']);
        if (!chosen) issue('secretId', 'required');
        else if (oauth && destination && chosen.host === destination && chosen.apiHost !== destinations.api)
          issue(
            'secretId',
            t('connections.errors.secretApiHost', {
              host: chosen.apiHost ?? '—',
              destination: destinations.api ?? '—',
            }),
          );
        else if (!destination || chosen.host !== destination)
          issue(
            'secretId',
            t('connections.errors.secretHost', { host: chosen.host ?? '—', destination: destination ?? '—' }),
          );
        else if (Boolean(chosen.keytab) !== isLegacyKerberized(values))
          issue(
            'secretId',
            t(isLegacyKerberized(values) ? 'connections.errors.notKeytab' : 'connections.errors.keytab'),
          );
      }
      if (mode === 'create' && secretMode === 'new') {
        if (!destination) issue('secretName', t('connections.errors.noDestination'));
        if (!SECRET_NAME.test(text(values['secretName'])))
          issue('secretName', t('connections.errors.secretName'));
        if (oauth && !destinations.api) issue('secretName', t('connections.errors.noDestination'));
        const valueKey = isJwtBearer(values) ? 'secretKey' : 'secretValue';
        const value = raw(values[valueKey]);
        if (value.trim() === '') issue(valueKey, 'required');
        else if (oauth) {
          const problem = isJwtBearer(values) ? serviceAccountKeyProblem(value) : clientSecretProblem(value);
          if (problem) issue(valueKey, t(problem));
        }
      }
    });
}

type Issue = (path: string, message: string) => void;

/** The OAuth fields (ADR 0112): same rules as `DataConnections#oauth`, each under ITS field. */
function oauthIssues(t: TFunction, values: Record<string, unknown>, issue: Issue) {
  const jwt = isJwtBearer(values);
  if (!BASE_URL_HTTPS.test(text(values['baseUrl'])) && text(values['baseUrl']) !== '')
    issue('baseUrl', t('connections.errors.baseUrlHttps'));
  const tokenUrl = text(values['tokenUrl']);
  const port = /^https:\/\/[^/:]+:(\d+)/u.exec(tokenUrl)?.[1];
  const path = /^https:\/\/[^/]+(\/.*)?$/u.exec(tokenUrl)?.[1] ?? '';
  if (tokenUrl === '') issue('tokenUrl', 'required');
  else if (
    !TOKEN_URL.test(tokenUrl) ||
    (port !== undefined && Number(port) > PORT_MAX) ||
    path.includes('..') ||
    path.includes('//')
  )
    issue('tokenUrl', t('connections.errors.tokenUrl'));
  const clientId = text(values['clientId']);
  if (clientId === '') {
    if (!jwt) issue('clientId', 'required');
  } else if (!OAUTH_ID.test(clientId)) issue('clientId', t('connections.errors.oauthId'));
  const scopes = text(values['scope'])
    .split(/\s+/u)
    .filter((token) => token !== '');
  if (scopes.length === 0) {
    if (jwt) issue('scope', 'required');
  } else if (scopes.join(' ').length > MAX_SCOPE)
    issue('scope', t('connections.errors.scopeLength', { max: MAX_SCOPE }));
  else if (scopes.some((token) => !SCOPE_TOKEN.test(token)))
    issue('scope', t('connections.errors.scopeToken'));
  const subject = text(values['tokenSubject']);
  if (jwt && subject !== '' && !OAUTH_ID.test(subject))
    issue('tokenSubject', t('connections.errors.oauthId'));
}

/** The client secret fits on ONE line (the run sends it as is to the token endpoint). */
type SecretProblem =
  | 'connections.errors.clientSecretLines'
  | 'connections.errors.keyFileNoKey'
  | 'connections.errors.keyFileJson';

function clientSecretProblem(value: string): SecretProblem | undefined {
  return /[\r\n]/u.test(value) ? 'connections.errors.clientSecretLines' : undefined;
}

/**
 * A service account key: the JSON file issued by Google (carrying `private_key`), or a
 * PEM key alone. The backend reads the key again at use; this only rejects the obviously wrong file.
 */
function serviceAccountKeyProblem(value: string): SecretProblem | undefined {
  const key = value.trim();
  if (!key.startsWith('{')) return undefined;
  try {
    const parsed: unknown = JSON.parse(key);
    const privateKey =
      typeof parsed === 'object' && parsed !== null
        ? (parsed as Record<string, unknown>)['private_key']
        : undefined;
    return typeof privateKey === 'string' && privateKey !== ''
      ? undefined
      : 'connections.errors.keyFileNoKey';
  } catch {
    return 'connections.errors.keyFileJson';
  }
}

export function connectionDefaults(type: ConnectionType = 'postgresql'): FormValues {
  return {
    name: '',
    description: '',
    type,
    host: '',
    port: undefined,
    database: '',
    schema: '',
    username: '',
    sslMode: SSL_DEFAULT,
    bucket: '',
    baseUrl: '',
    path: '',
    authType: 'none',
    authHeader: '',
    tokenUrl: '',
    clientId: '',
    scope: '',
    tokenSubject: '',
    rpcPort: undefined,
    kerberosPrincipal: '',
    kerberosKdcs: '',
    kerberosServicePrincipal: '',
    kerberosIdentity: IDENTITY_NONE,
    kerberosLegacy: false,
    kerberosManaged: false,
    datanodes: '',
    catalogSync: false,
    hiveVersion: HIVE_VERSION_DEFAULT,
    hostKey: '',
    secretMode: 'existing',
    secretId: '',
    secretName: '',
    secretValue: '',
    secretKey: '',
  };
}

/** Values of the definition form, from the connection read. */
export function connectionValues(connection: ContractConnection): FormValues {
  return {
    ...connectionDefaults(typeOf({ type: connection.type }) ?? 'postgresql'),
    ...(connection.type === MODULE_TYPE ? { type: moduleChoice(connection.kind ?? '') } : {}),
    name: connection.name ?? '',
    description: connection.description ?? '',
    host: connection.host ?? '',
    port: connection.port,
    database: connection.database ?? '',
    schema: connection.schema ?? '',
    username: connection.username ?? '',
    sslMode: connection.ssl_mode ?? SSL_DEFAULT,
    bucket: connection.bucket_id ?? '',
    baseUrl: connection.base_url ?? '',
    path: connection.path ?? '',
    authType: connection.auth_type ?? 'none',
    authHeader: connection.auth_header ?? '',
    tokenUrl: connection.token_url ?? '',
    clientId: connection.client_id ?? '',
    scope: connection.scope ?? '',
    tokenSubject: connection.token_subject ?? '',
    rpcPort: connection.rpc_port,
    kerberosPrincipal: connection.kerberos_principal ?? '',
    kerberosKdcs: (connection.kerberos_kdcs ?? []).join(', '),
    kerberosServicePrincipal: connection.kerberos_service_principal ?? '',
    kerberosIdentity: connection.kerberos_identity_id ?? IDENTITY_NONE,
    // A connection in the old mode opens expanded on its fields; an identity, on the selector.
    kerberosLegacy: Boolean(connection.kerberos_principal) || connection.kerberos_managed === true,
    kerberosManaged: connection.kerberos_managed === true,
    datanodes: (connection.datanodes ?? []).join(', '),
    catalogSync: connection.catalog_sync === true,
    hiveVersion: connection.hive_version ?? HIVE_VERSION_DEFAULT,
    hostKey: connection.host_key ?? '',
    secretMode: connection.secret_id ? 'existing' : 'none',
    secretId: connection.secret_id ?? '',
  };
}

export function connectionFields(
  t: TFunction,
  catalogs: ConnectionCatalogs,
  mode: 'create' | 'edit',
): FieldSpec[] {
  const type = (values: Record<string, unknown>) => typeOf(values);
  const kinds = catalogs.kinds ?? [];
  /** ADR 0140: a declared kind brings its own version of these fields. */
  const ofKinds = (describe: (kind: ConnectionKind) => FieldSpec | undefined) =>
    kindFields(kinds, 'type', describe);
  const isDeclared = (values: Record<string, unknown>) => declaredKind(values, kinds) !== undefined;
  const db = (values: Record<string, unknown>) => isDatabaseType(values['type']) && !isDeclared(values);
  const typeField: FieldSpec = {
    name: 'type',
    kind: 'select',
    label: t('connections.fields.type'),
    required: true,
    options: [
      ...CONNECTION_TYPES.map((value) => ({ value, label: t(`connections.types.${value}`) })),
      ...kinds.map((kind) => ({ value: moduleChoice(kind.id), label: kind.label })),
    ],
  };
  const portField: FieldSpec = {
    name: 'port',
    kind: 'number',
    label: t('connections.fields.port'),
    min: 1,
    max: PORT_MAX,
  };
  const fields: FieldSpec[] = [
    {
      name: 'name',
      kind: 'text',
      label: t('connections.fields.name'),
      description: t('connections.fields.nameHelp'),
      required: true,
      placeholder: 'pg-conso',
    },
    { ...typeField, visibleWhen: (values) => !isDeclared(values) },
    ...ofKinds((kind) => described(typeField, kindNote(t, kind))),
    {
      name: 'host',
      kind: 'text',
      label: t('connections.fields.host'),
      required: true,
      placeholder: 'pg.example.internal',
      visibleWhen: (values) => usesHost(values['type']),
    },
    ...CONNECTION_TYPES.filter((type) => usesHost(type)).map((type): FieldSpec => ({
      ...portField,
      description: builtinPortHelp(t, type, defaultPort(type)),
      visibleWhen: (values) => values['type'] === type,
    })),
    ...ofKinds((kind) => described(portField, kindPortHelp(t, kind))),
    {
      name: 'database',
      kind: 'text',
      label: t('connections.fields.database'),
      description: t('connections.fields.databaseHelp'),
      visibleWhen: db,
    },
    ...ofKinds((kind) =>
      kind.database === 'none'
        ? undefined
        : {
            name: 'database',
            kind: 'text',
            label: t('connections.fields.database'),
            required: kind.database === 'required',
          },
    ),
    {
      name: 'schema',
      kind: 'text',
      label: t('connections.fields.schema'),
      placeholder: 'public',
      visibleWhen: db,
    },
    ...ofKinds(() => ({ name: 'schema', kind: 'text', label: t('connections.fields.schema') })),
    {
      name: 'username',
      kind: 'text',
      label: t('connections.fields.username'),
      visibleWhen: (values) =>
        usesHost(values['type']) && !isKerberized(values) && !NO_PATH_TYPES.includes(type(values) ?? ''),
    },
    {
      name: 'sslMode',
      kind: 'select',
      label: t('connections.fields.sslMode'),
      description: t('connections.fields.sslModeHelp'),
      options: [
        { value: SSL_DEFAULT, label: t('connections.sslModes.default') },
        ...SSL_MODES.map((value) => ({ value, label: t(`connections.sslModes.${value}`) })),
      ],
      visibleWhen: db,
    },
    ...ofKinds((kind) => ({
      name: 'sslMode',
      kind: 'select',
      label: t('connections.fields.sslMode'),
      options: kindSslOptions(t, kind),
    })),
    {
      name: 'rpcPort',
      kind: 'number',
      label: t('connections.fields.rpcPort'),
      description: t('connections.fields.rpcPortHelp'),
      min: 1,
      max: PORT_MAX,
      visibleWhen: (values) => type(values) === 'hdfs',
    },
    {
      name: 'datanodes',
      kind: 'text',
      label: t('connections.fields.datanodes'),
      description: t('connections.fields.datanodesHelp'),
      placeholder: 'dn1.example.internal, dn2.example.internal',
      wide: true,
      visibleWhen: (values) => type(values) === 'hdfs',
    },
    {
      name: 'kerberosIdentity',
      kind: 'select',
      label: t('kerberosK2.connection.identity'),
      description: catalogs.identitiesUnavailable
        ? t('kerberosK2.connection.identitiesUnavailable')
        : t('kerberosK2.connection.identityHelp'),
      options: [
        { value: IDENTITY_NONE, label: t('kerberosK2.connection.identityNone') },
        ...(catalogs.identities ?? []),
      ],
      wide: true,
      visibleWhen: usesIdentity,
    },
    {
      name: 'kerberosLegacy',
      kind: 'switch',
      label: t('kerberosK2.connection.legacy'),
      description: t('kerberosK2.connection.legacyHelp'),
      wide: true,
      visibleWhen: usesKerberos,
    },
    {
      name: 'kerberosPrincipal',
      kind: 'text',
      label: t('connections.fields.kerberosPrincipal'),
      description: t('connections.fields.kerberosPrincipalHelp'),
      placeholder: 'graal-svc@EXAMPLE.COM',
      wide: true,
      visibleWhen: (values) => usesLegacyKerberos(values) && values['kerberosManaged'] !== true,
    },
    {
      name: 'kerberosKdcs',
      kind: 'text',
      label: t('connections.fields.kerberosKdcs'),
      description: t('connections.fields.kerberosKdcsHelp'),
      required: true,
      placeholder: 'kdc1.example.internal, kdc2.example.internal:88',
      visibleWhen: isLegacyKerberized,
    },
    {
      name: 'kerberosServicePrincipal',
      kind: 'text',
      label: t('connections.fields.kerberosServicePrincipal'),
      description: t('connections.fields.kerberosServicePrincipalHelp'),
      placeholder: 'nn/_HOST@EXAMPLE.COM',
      visibleWhen: isKerberized,
    },
    {
      name: 'hiveVersion',
      kind: 'select',
      label: t('connections.fields.hiveVersion'),
      description: t('connections.fields.hiveVersionHelp'),
      options: [
        { value: HIVE_VERSION_DEFAULT, label: t('connections.hiveVersions.default') },
        ...HIVE_VERSIONS.map((value) => ({ value, label: t(`connections.hiveVersions.v${value}`) })),
      ],
      visibleWhen: (values) => type(values) === 'hive-metastore',
    },
    {
      name: 'catalogSync',
      kind: 'switch',
      label: t('connections.fields.catalogSync'),
      description: t('connections.fields.catalogSyncHelp'),
      visibleWhen: (values) => type(values) === 'hive-metastore',
    },
    {
      name: 'hostKey',
      kind: 'text',
      label: t('connections.fields.hostKey'),
      description: t('connections.fields.hostKeyHelp'),
      placeholder: 'SHA256:…',
      wide: true,
      visibleWhen: (values) => type(values) === 'sftp',
    },
    {
      name: 'bucket',
      kind: 'select',
      label: t('connections.fields.bucket'),
      required: true,
      options: catalogs.buckets,
      visibleWhen: (values) => type(values) === 's3',
    },
    {
      name: 'baseUrl',
      kind: 'text',
      label: t('connections.fields.baseUrl'),
      description: t('connections.fields.baseUrlHelp'),
      required: true,
      placeholder: 'https://api.example.com',
      visibleWhen: (values) => type(values) === 'http',
    },
    {
      name: 'authType',
      kind: 'select',
      label: t('connections.fields.authType'),
      options: AUTH_TYPES.map((value) => ({ value, label: t(`connections.authTypes.${value}`) })),
      visibleWhen: (values) => type(values) === 'http',
    },
    {
      name: 'authHeader',
      kind: 'text',
      label: t('connections.fields.authHeader'),
      required: true,
      placeholder: 'X-Api-Key',
      visibleWhen: (values) => type(values) === 'http' && values['authType'] === 'header',
    },
    {
      name: 'tokenUrl',
      kind: 'text',
      label: t('connections.fields.tokenUrl'),
      description: t('connections.fields.tokenUrlHelp'),
      required: true,
      placeholder: 'https://login.microsoftonline.com/<tenant>/oauth2/v2.0/token',
      visibleWhen: isOAuth,
    },
    {
      name: 'clientId',
      kind: 'text',
      label: t('connections.fields.clientId'),
      description: t('connections.fields.clientIdHelp'),
      required: true,
      visibleWhen: (values) => isOAuth(values) && !isJwtBearer(values),
    },
    {
      name: 'clientId',
      kind: 'text',
      label: t('connections.fields.clientId'),
      description: t('connections.fields.clientIdJwtHelp'),
      visibleWhen: isJwtBearer,
    },
    {
      name: 'scope',
      kind: 'text',
      label: t('connections.fields.scope'),
      description: t('connections.fields.scopeHelp'),
      required: true,
      placeholder: 'https://graph.microsoft.com/.default',
      visibleWhen: isJwtBearer,
    },
    {
      name: 'scope',
      kind: 'text',
      label: t('connections.fields.scope'),
      description: t('connections.fields.scopeOptionalHelp'),
      placeholder: 'api://<application>/.default',
      visibleWhen: (values) => isOAuth(values) && !isJwtBearer(values),
    },
    {
      name: 'tokenSubject',
      kind: 'text',
      label: t('connections.fields.tokenSubject'),
      description: t('connections.fields.tokenSubjectHelp'),
      visibleWhen: isJwtBearer,
    },
    {
      name: 'path',
      kind: 'text',
      label: t('connections.fields.path'),
      description: t('connections.fields.pathHelp'),
      wide: true,
      visibleWhen: (values) =>
        type(values) !== undefined &&
        !isDatabaseType(values['type']) &&
        !NO_PATH_TYPES.includes(type(values) ?? ''),
    },
    {
      name: 'secretMode',
      kind: 'select',
      label: t('connections.fields.secretMode'),
      description: t('connections.fields.secretModeHelp'),
      options: SECRET_MODES.filter((value) => mode === 'create' || value !== 'new').map((value) => ({
        value,
        label: t(`connections.secretModes.${value}`),
      })),
      visibleWhen: usesSecret,
    },
    {
      name: 'secretId',
      kind: 'select',
      label: t('connections.fields.secretId'),
      description: t('connections.fields.secretIdHelp'),
      required: true,
      options: catalogs.secrets.map((secret) => ({
        value: secret.id,
        label: secret.host ? `${secret.name} — ${secret.host}` : secret.name,
      })),
      visibleWhen: (values) => usesSecret(values) && values['secretMode'] === 'existing',
    },
    ...(mode === 'create'
      ? ([
          {
            name: 'secretName',
            kind: 'text',
            label: t('connections.fields.secretName'),
            description: t('connections.fields.secretNameHelp'),
            required: true,
            placeholder: 'PG_CONSO_PASSWORD',
            visibleWhen: (values) => usesSecret(values) && values['secretMode'] === 'new',
          },
          {
            name: 'secretValue',
            kind: 'secret',
            label: t('connections.fields.secretValue'),
            description: t('connections.fields.secretValueHelp'),
            required: true,
            visibleWhen: (values) =>
              usesSecret(values) &&
              values['secretMode'] === 'new' &&
              type(values) !== 'sftp' &&
              !isJwtBearer(values) &&
              !isLegacyKerberized(values),
          },
          // SFTP: a password, or a private key (the server tells them apart by its first line).
          {
            name: 'secretValue',
            kind: 'secret',
            multiline: true,
            label: t('connections.fields.secretValue'),
            description: t('connections.fields.secretSftpHelp'),
            required: true,
            visibleWhen: (values) =>
              usesSecret(values) && values['secretMode'] === 'new' && type(values) === 'sftp',
          },
          {
            name: 'secretValue',
            kind: 'secret',
            label: t('connections.fields.secretValue'),
            description: t('connections.fields.secretKeytabHelp'),
            required: true,
            visibleWhen: (values) =>
              usesSecret(values) && values['secretMode'] === 'new' && isLegacyKerberized(values),
          },
          {
            name: 'secretKey',
            kind: 'secret',
            multiline: true,
            accept: '.json,.pem,.key',
            label: t('connections.fields.secretKey'),
            description: t('connections.fields.secretKeyHelp'),
            required: true,
            visibleWhen: (values) =>
              usesSecret(values) && values['secretMode'] === 'new' && isJwtBearer(values),
          },
        ] satisfies FieldSpec[])
      : []),
    {
      name: 'description',
      kind: 'textarea',
      label: t('connections.fields.description'),
      rows: 2,
      wide: true,
    },
  ];
  // The type does not change after creation (the backend rejects it): the definition does not show it.
  return mode === 'edit' ? fields.filter((field) => field.name !== 'type') : fields;
}

/** The contract's fields, from flat values: only those of the type, never an empty string. */
function contractFields(values: FormValues): Omit<ConnectionInput, 'name' | 'type'> {
  const type = typeOf(values);
  const out: Record<string, unknown> = {};
  const put = (key: string, value: unknown) => {
    if (typeof value === 'string' ? value.trim() !== '' : value !== undefined && value !== null)
      out[key] = typeof value === 'string' ? value.trim() : value;
  };
  put('description', values['description']);
  if (usesHost(type)) {
    put('host', values['host']);
    put('port', values['port']);
    if (!isKerberized(values) && !NO_PATH_TYPES.includes(type ?? '')) put('username', values['username']);
  }
  if (isDatabaseType(type)) {
    put('database', values['database']);
    put('schema', values['schema']);
    if (values['sslMode'] !== SSL_DEFAULT) put('ssl_mode', values['sslMode']);
  }
  if (type === 'hdfs') {
    put('rpc_port', values['rpcPort']);
    const datanodes = hostList(values['datanodes']);
    if (datanodes.length > 0) out['datanodes'] = datanodes;
  }
  if (type === 'hive-metastore' && values['catalogSync'] === true) out['catalog_sync'] = true;
  if (type === 'hive-metastore' && values['hiveVersion'] !== HIVE_VERSION_DEFAULT) {
    put('hive_version', values['hiveVersion']);
  }
  const identity = chosenIdentity(values);
  if (identity) out['kerberos_identity_id'] = identity;
  if (isLegacyKerberized(values)) {
    put('kerberos_principal', values['kerberosPrincipal']);
    out['kerberos_kdcs'] = hostList(values['kerberosKdcs']);
  } else if (usesLegacyKerberos(values) && values['kerberosManaged'] === true) out['kerberos_managed'] = true;
  if (isKerberized(values)) put('kerberos_service_principal', values['kerberosServicePrincipal']);
  if (type === 'sftp') put('host_key', values['hostKey']);
  if (type === 's3') put('bucket_id', values['bucket']);
  if (type === 'http') {
    put('base_url', values['baseUrl']);
    put('auth_type', values['authType']);
    if (values['authType'] === 'header') put('auth_header', values['authHeader']);
    if (isOAuth(values)) {
      put('token_url', values['tokenUrl']);
      put('client_id', values['clientId']);
      put('scope', text(values['scope']).split(/\s+/u).filter(Boolean).join(' '));
      if (isJwtBearer(values)) put('token_subject', values['tokenSubject']);
    }
  }
  if (type !== undefined && !isDatabaseType(type) && !NO_PATH_TYPES.includes(type))
    put('path', values['path']);
  if (usesSecret(values) && values['secretMode'] === 'existing') put('secret_id', values['secretId']);
  return out;
}

/** What creation sends: the connection, and the secret to create first if there is one. */
export type ConnectionCreatePayload = {
  connection: ConnectionInput;
  secret?: { name: string; data: string; description?: string; labels: Record<string, string> };
};

export function toConnectionPayload(
  values: FormValues,
  projectId: string,
  kinds: readonly ConnectionKind[] = [],
): ConnectionCreatePayload {
  const type = typeOf(values) ?? 'postgresql';
  const connection: ConnectionInput = { name: text(values['name']), type, ...contractFields(values) };
  const kind = declaredKind(values, kinds);
  if (kind) {
    connection.kind = kind.id;
    // A value left over from another type choice: the field is hidden for this kind.
    if (kind.database === 'none') delete connection.database;
  }
  const oauth = isOAuth(values);
  const destinations = oauthDestinations(values);
  // OAuth: the secret goes to the token endpoint (`lowcode-host`), the obtained token to the API
  // (`lowcode-api-host`).
  const destination = oauth ? destinations.token : formDestination(values, kinds);
  if (!usesSecret(values) || values['secretMode'] !== 'new' || !destination) return { connection };
  const typed = raw(isJwtBearer(values) ? values['secretKey'] : values['secretValue']);
  return {
    connection,
    secret: {
      name: text(values['secretName']),
      // The platform opens this secret: base64. A keytab is binary, typed already encoded.
      data: isLegacyKerberized(values) ? typed : encodeSecretValue(typed),
      description: text(values['name']),
      labels: {
        [PROJECT_LABEL]: projectId,
        [HOST_LABEL]: destination,
        ...(oauth && destinations.api ? { [API_HOST_LABEL]: destinations.api } : {}),
        ...(isLegacyKerberized(values) ? { [KEYTAB_LABEL]: 'true' } : {}),
      },
    },
  };
}

/**
 * Definition: the COMPLETE edited object (`toJsonPatch` compares with the original) — the type's fields
 * replaced, a cleared field removed (never set to `''`), the server fields (`id`, `owner`…) kept.
 */
const EDITABLE = [
  'description',
  'host',
  'port',
  'database',
  'schema',
  'username',
  'secret_id',
  'bucket_id',
  'base_url',
  'path',
  'host_key',
  'ssl_mode',
  'auth_type',
  'auth_header',
  'token_url',
  'client_id',
  'scope',
  'token_subject',
  'rpc_port',
  'kerberos_principal',
  'kerberos_kdcs',
  'kerberos_service_principal',
  'kerberos_managed',
  'kerberos_identity_id',
  'datanodes',
  'catalog_sync',
  'hive_version',
] as const;

export function toConnectionEditPayload(
  connection: ContractConnection,
  values: FormValues,
): ContractConnection {
  const next: Record<string, unknown> = { ...connection, name: text(values['name']) };
  for (const key of EDITABLE) delete next[key];
  return { ...next, ...contractFields({ ...values, type: connection.type }) } as ContractConnection;
}
