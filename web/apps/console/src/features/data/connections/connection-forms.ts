// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { FieldOption, FieldSpec, FormValues } from '@/components/patterns';
import { SECRET_NAME } from '@/features/access/access-forms';
import {
  API_HOST_LABEL,
  AUTH_TYPES,
  BUCKET_SECRET_LABEL,
  CONNECTION_TYPES,
  HIVE_VERSIONS,
  connectionDestination,
  HOST_LABEL,
  isDatabaseType,
  KEYTAB_LABEL,
  OAUTH_AUTH_TYPES,
  PROJECT_LABEL,
  SSL_MODES,
  type ConnectionInput,
  type ConnectionType,
  type ContractConnection,
} from './connection-api';

/**
 * Formulaires des connexions de données (lot L07) : création (champs qui changent selon le type),
 * définition (JSON Patch). Purs, testés par `connection-forms.test.ts`, et rejoués par le test de
 * contrat des mocks (`handlers.contract.l07.ts`) : ce que la console envoie est validé contre
 * `merged.yaml`.
 *
 * Le secret : on en CHOISIT un du projet (labels `graal.systems/project` = le projet et
 * `lowcode-host` = la destination — sinon le backend refuse en `CONNECTION_SECRET`), ou on le CRÉE
 * ici avec ces deux labels (`POST /secrets`, comme l'écran des secrets). La valeur saisie part une
 * fois dans `POST /secrets` ; la connexion n'en porte que l'identifiant.
 */
export type SecretChoice = {
  id: string;
  name: string;
  host?: string | undefined;
  /** `lowcode-api-host` (ADR 0112) : l'hôte de `base_url`, exigé en plus pour un mode OAuth. */
  apiHost?: string | undefined;
  keytab?: boolean;
};
export type ConnectionCatalogs = {
  buckets: FieldOption[];
  secrets: SecretChoice[];
  /** ADR 0114, K2 : les identités Kerberos du projet (nom, principal). Absent : aucune. */
  identities?: FieldOption[];
  /** Les identités ne sont pas servies (501) ou pas lisibles : seul l'ancien mode reste. */
  identitiesUnavailable?: boolean;
  /** ADR 0114, K3b : les identités à jetons de délégation (`cluster-secret`, `delegation-token`) — `hdfs` seulement. */
  tokenIdentities?: readonly string[];
};

export const SECRET_MODES = ['none', 'existing', 'new'] as const;
export type SecretMode = (typeof SECRET_MODES)[number];
/** Valeur du sélecteur « chiffrement » qui n'envoie rien : le défaut du pilote. */
export const SSL_DEFAULT = 'default';
/** Valeur du sélecteur « version de Hive » qui n'envoie rien : le client intégré de Spark. */
export const HIVE_VERSION_DEFAULT = 'default';
/** Valeur du sélecteur « Identité Kerberos » qui n'envoie rien : authentification simple. */
export const IDENTITY_NONE = 'none';

/** Nom d'une connexion : il sert de repère dans les DAG et les journaux. */
export const CONNECTION_NAME = /^[a-z0-9][a-z0-9_-]{0,62}$/u;
const BASE_URL = /^https?:\/\/[^/\s?#]+$/u;
/** Les règles du backend (`DataConnections`, ADR 0112), reproduites avant l'envoi. */
const BASE_URL_HTTPS = /^https:\/\/[^/\s?#]+$/u;
export const TOKEN_URL =
  /^https:\/\/[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?(?::[1-9][0-9]{0,4})?(?:\/[A-Za-z0-9._~!$&'()*+,;=:@%/-]{0,1024})?$/u;
export const OAUTH_ID = /^[\x21-\x7E]{1,255}$/u;
export const SCOPE_TOKEN = /^[\x21\x23-\x5B\x5D-\x7E]+$/u;
export const MAX_SCOPE = 1024;
const PORT_MAX = 65_535;
/** Un principal Kerberos (`nom[/instance]@REALM`), la règle du backend (`DataConnections.PRINCIPAL`). */
export const KERBEROS_PRINCIPAL = /^[A-Za-z0-9._-]{1,64}(\/[A-Za-z0-9._-]{1,253})?@[A-Za-z0-9.-]{1,253}$/u;
const HOST_PORT = /^[A-Za-z0-9.-]{1,253}(:\d{1,5})?$/u;
const MAX_KDCS = 5;
const MAX_DATANODES = 64;

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');
const raw = (value: unknown) => (typeof value === 'string' ? value : '');
const typeOf = (values: Record<string, unknown>): ConnectionType | undefined =>
  CONNECTION_TYPES.find((type) => type === values['type']);
/** Une liste saisie en texte (virgules, espaces ou retours à la ligne), sans doublon. */
export const hostList = (value: unknown): string[] => [
  ...new Set(
    text(value)
      .split(/[\s,]+/u)
      .filter((entry) => entry !== ''),
  ),
];
/**
 * Les types qui s'authentifient par Kerberos (ADR 0105, 0106 ; Kafka : ADR 0114). Kafka ne se déclare QU'avec
 * Kerberos (SASL GSSAPI).
 */
export const KERBEROS_TYPES: readonly ConnectionType[] = ['hdfs', 'hive-metastore', 'kafka'];
export const usesKerberos = (values: Record<string, unknown>) => {
  const type = typeOf(values);
  return type !== undefined && KERBEROS_TYPES.includes(type);
};
/**
 * L'ANCIEN mode (ADR 0114, K2 : `kerberos_principal`, `kerberos_kdcs`, `kerberos_managed` dépréciés, acceptés toute
 * la v1) : principal, KDC et keytab sur la connexion, replié sous « Ancien mode ». Sinon, le sélecteur
 * « Identité Kerberos » (`kerberos_identity_id`).
 */
export const usesLegacyKerberos = (values: Record<string, unknown>) =>
  usesKerberos(values) && values['kerberosLegacy'] === true;
export const usesIdentity = (values: Record<string, unknown>) =>
  usesKerberos(values) && values['kerberosLegacy'] !== true;
/** L'identité choisie (`kerberos_identity_id`), ou rien. */
export const chosenIdentity = (values: Record<string, unknown>) => {
  const identity = text(values['kerberosIdentity']);
  return usesIdentity(values) && identity !== '' && identity !== IDENTITY_NONE ? identity : undefined;
};
/** Ancien mode avec un principal saisi : KDC et keytab exigés (ADR 0105, lot H1 ; métastore Hive, ADR 0106). */
export const isLegacyKerberized = (values: Record<string, unknown>) =>
  usesLegacyKerberos(values) && text(values['kerberosPrincipal']) !== '';
/** Une connexion kerbérisée : une identité choisie, ou l'ancien mode (principal saisi, ou KDC géré). */
export const isKerberized = (values: Record<string, unknown>) =>
  chosenIdentity(values) !== undefined ||
  isLegacyKerberized(values) ||
  (usesLegacyKerberos(values) && values['kerberosManaged'] === true);

/** Une connexion `http` en mode OAuth (ADR 0112) : le jeton est obtenu par le run. */
export const isOAuth = (values: Record<string, unknown>) =>
  typeOf(values) === 'http' && OAUTH_AUTH_TYPES.some((mode) => mode === values['authType']);
export const isJwtBearer = (values: Record<string, unknown>) =>
  typeOf(values) === 'http' && values['authType'] === 'oauth2-jwt-bearer';

/** Les champs qu'un type montre. */
export const usesHost = (type: unknown) =>
  isDatabaseType(type) || type === 'sftp' || type === 'hdfs' || type === 'hive-metastore' || type === 'kafka';
/** Ni utilisateur ni chemin : le métastore Hive et le broker Kafka. */
const NO_PATH_TYPES: readonly string[] = ['hive-metastore', 'kafka'];
export const usesSecret = (values: Record<string, unknown>) => {
  const type = typeOf(values);
  if (!type || type === 's3') return false;
  if (type === 'http') return values['authType'] !== undefined && values['authType'] !== 'none';
  // hdfs, métastore Hive, Kafka : un secret seulement en ANCIEN mode Kerberos (la keytab) ; une identité porte la
  // sienne, et sans Kerberos, aucun.
  if (KERBEROS_TYPES.includes(type)) return isLegacyKerberized(values);
  return true;
};

/** La destination (`hôte:port`) des valeurs du formulaire : le label `lowcode-host` attendu. */
export function formDestination(values: Record<string, unknown>): string | undefined {
  return connectionDestination({
    type: typeOf(values),
    host: text(values['host']) || undefined,
    port: typeof values['port'] === 'number' ? values['port'] : undefined,
    base_url: text(values['baseUrl']) || undefined,
  });
}

/**
 * Les deux hôtes qu'un secret OAuth lie (ADR 0112) : `token` (hôte de `token_url`, label `lowcode-host`,
 * là où part le secret client ou l'assertion) et `api` (hôte de `base_url`, label `lowcode-api-host`, là
 * où part le jeton obtenu).
 */
export function oauthDestinations(values: Record<string, unknown>): { token?: string; api?: string } {
  const token = connectionDestination({ type: 'http', base_url: text(values['tokenUrl']) || undefined });
  const api = formDestination(values);
  return { ...(token ? { token } : {}), ...(api ? { api } : {}) };
}

/** Les secrets PROPOSÉS : ceux du projet, jamais un secret de bucket. */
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
 * Schéma de création ou de définition. Les règles qui dépendent du type sont posées par
 * `superRefine`, chacune sur SON champ (le pattern affiche l'erreur sous le contrôle).
 */
export function connectionSchema(t: TFunction, catalogs: ConnectionCatalogs, mode: 'create' | 'edit') {
  return z
    .looseObject({
      name: z
        .custom<string>((value) => text(value) !== '', 'required')
        .refine((value) => CONNECTION_NAME.test(text(value)), t('connections.errors.name')),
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
      // Un mode OAuth lie le secret à l'hôte du point de jeton ; `lowcode-api-host` porte celui de l'API.
      const destination = oauth ? destinations.token : formDestination(values);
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

/** Les champs OAuth (ADR 0112) : mêmes règles que `DataConnections#oauth`, chacune sous SON champ. */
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

/** Le secret client tient sur UNE ligne (le run l'envoie tel quel au point de jeton). */
type SecretProblem =
  | 'connections.errors.clientSecretLines'
  | 'connections.errors.keyFileNoKey'
  | 'connections.errors.keyFileJson';

function clientSecretProblem(value: string): SecretProblem | undefined {
  return /[\r\n]/u.test(value) ? 'connections.errors.clientSecretLines' : undefined;
}

/**
 * La clé d'un compte de service : le fichier JSON remis par Google (porteur de `private_key`), ou une
 * clé PEM seule. Le backend relit la clé à l'usage ; ceci n'écarte que le fichier évidemment faux.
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

/** Valeurs du formulaire de définition, depuis la connexion lue. */
export function connectionValues(connection: ContractConnection): FormValues {
  return {
    ...connectionDefaults(typeOf({ type: connection.type }) ?? 'postgresql'),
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
    // Une connexion de l'ancien mode s'ouvre dépliée sur ses champs ; une identité, sur le sélecteur.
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
  const db = (values: Record<string, unknown>) => isDatabaseType(values['type']);
  const fields: FieldSpec[] = [
    {
      name: 'name',
      kind: 'text',
      label: t('connections.fields.name'),
      description: t('connections.fields.nameHelp'),
      required: true,
      placeholder: 'pg-conso',
    },
    {
      name: 'type',
      kind: 'select',
      label: t('connections.fields.type'),
      required: true,
      options: CONNECTION_TYPES.map((value) => ({ value, label: t(`connections.types.${value}`) })),
    },
    {
      name: 'host',
      kind: 'text',
      label: t('connections.fields.host'),
      required: true,
      placeholder: 'pg.exemple.internal',
      visibleWhen: (values) => usesHost(values['type']),
    },
    {
      name: 'port',
      kind: 'number',
      label: t('connections.fields.port'),
      description: t('connections.fields.portHelp'),
      min: 1,
      max: PORT_MAX,
      visibleWhen: (values) => usesHost(values['type']),
    },
    {
      name: 'database',
      kind: 'text',
      label: t('connections.fields.database'),
      description: t('connections.fields.databaseHelp'),
      visibleWhen: db,
    },
    {
      name: 'schema',
      kind: 'text',
      label: t('connections.fields.schema'),
      placeholder: 'public',
      visibleWhen: db,
    },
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
      placeholder: 'dn1.exemple.internal, dn2.exemple.internal',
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
      placeholder: 'graal-svc@EXEMPLE.FR',
      wide: true,
      visibleWhen: (values) => usesLegacyKerberos(values) && values['kerberosManaged'] !== true,
    },
    {
      name: 'kerberosKdcs',
      kind: 'text',
      label: t('connections.fields.kerberosKdcs'),
      description: t('connections.fields.kerberosKdcsHelp'),
      required: true,
      placeholder: 'kdc1.exemple.internal, kdc2.exemple.internal:88',
      visibleWhen: isLegacyKerberized,
    },
    {
      name: 'kerberosServicePrincipal',
      kind: 'text',
      label: t('connections.fields.kerberosServicePrincipal'),
      description: t('connections.fields.kerberosServicePrincipalHelp'),
      placeholder: 'nn/_HOST@EXEMPLE.FR',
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
      placeholder: 'https://api.exemple.fr',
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
        type(values) !== undefined && !db(values) && !NO_PATH_TYPES.includes(type(values) ?? ''),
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
              usesSecret(values) && values['secretMode'] === 'new' && !isJwtBearer(values),
          },
          {
            name: 'secretKey',
            kind: 'secret',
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
  // Le type ne change pas après la création (le backend le refuse) : la définition ne le montre pas.
  return mode === 'edit' ? fields.filter((field) => field.name !== 'type') : fields;
}

/** Les champs du contrat, depuis les valeurs plates : seuls ceux du type, jamais une chaîne vide. */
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

/** Ce que la création envoie : la connexion, et le secret à créer d'abord s'il y en a un. */
export type ConnectionCreatePayload = {
  connection: ConnectionInput;
  secret?: { name: string; data: string; description?: string; labels: Record<string, string> };
};

export function toConnectionPayload(values: FormValues, projectId: string): ConnectionCreatePayload {
  const type = typeOf(values) ?? 'postgresql';
  const connection: ConnectionInput = { name: text(values['name']), type, ...contractFields(values) };
  const oauth = isOAuth(values);
  const destinations = oauthDestinations(values);
  // OAuth : le secret part au point de jeton (`lowcode-host`), le jeton obtenu à l'API (`lowcode-api-host`).
  const destination = oauth ? destinations.token : formDestination(values);
  if (!usesSecret(values) || values['secretMode'] !== 'new' || !destination) return { connection };
  return {
    connection,
    secret: {
      name: text(values['secretName']),
      data: raw(isJwtBearer(values) ? values['secretKey'] : values['secretValue']),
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
 * Définition : l'objet COMPLET édité (`toJsonPatch` compare à l'original) — les champs du type
 * remplacés, un champ vidé retiré (jamais mis à `''`), les champs serveur (`id`, `owner`…) gardés.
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
