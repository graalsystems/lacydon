// SPDX-License-Identifier: Apache-2.0
/**
 * Classification of API call failures, shared by ALL patterns.
 *
 * Rule 2 of the root CLAUDE.md: a switched-off feature answers **501 `feature_disabled`**, never 404.
 * So it is not a crash but a legitimate response of the contract: patterns show it
 * as "feature unavailable", without a red toast and without a "Try again" button.
 */
import { ApiError } from '@graal/api';
import type { TFunction } from 'i18next';

export type ProblemKind = 'forbidden' | 'not-found' | 'unavailable' | 'busy' | 'error';

/**
 * `unavailable` = 501 (switched-off feature) · `busy` = 503/504 (database momentarily busy or slow:
 * retrying makes sense, unlike 501), or a warehouse that does not run (`idleWarehouse`) ·
 * `forbidden` = 401/403 · `not-found` = 404.
 */
export function classifyError(error: unknown): ProblemKind {
  if (error instanceof ApiError) {
    if (idleWarehouse(error)) return 'busy';
    if (error.status === 501) return 'unavailable';
    if (error.isBusy) return 'busy';
    if (error.status === 401 || error.status === 403) return 'forbidden';
    // Some permission refusals still answer 400: the code says what the status does not.
    if (error.status === 400 && error.code === 'UNAUTHORIZED') return 'forbidden';
    if (error.status === 404) return 'not-found';
  }
  return 'error';
}

/** True only for the contract's 501 `feature_disabled` (not for a bare 501). */
export function isFeatureDisabled(error: unknown): boolean {
  return error instanceof ApiError && error.isFeatureDisabled;
}

/** How a database is called, by the id a missing driver is reported under; another one keeps its id. */
const DATABASE_NAMES: Record<string, string> = {
  postgresql: 'PostgreSQL',
  mysql: 'MySQL',
  mariadb: 'MariaDB',
  oracle: 'Oracle',
  sqlserver: 'SQL Server',
  snowflake: 'Snowflake',
  db2: 'IBM DB2',
};

/**
 * The 501 of a database whose driver this installation lacks (`datawarehouse.driver.<type>`), said in the
 * person's language: which database, and who can add the driver. `undefined` for any other failure.
 */
export function missingDriver(t: TFunction, error: unknown): string | undefined {
  if (!(error instanceof ApiError) || !error.isFeatureDisabled) return undefined;
  const body = (typeof error.body === 'object' && error.body !== null ? error.body : {}) as ContractError;
  for (const text of [body.message, body.reason]) {
    const id = typeof text === 'string' && /datawarehouse\.driver\.([a-z0-9_-]+)/u.exec(text)?.[1];
    if (id) return t('patterns.driverMissing', { database: DATABASE_NAMES[id] ?? id });
  }
  return undefined;
}

type ContractError = { code?: unknown; message?: unknown; reason?: unknown; hint?: unknown };

/**
 * The 403 of a role given or removed beyond one's own rights (ADR 0143), said in the person's language with
 * what the server names: the permissions missing, or the latest end date. `undefined` for any other failure.
 */
export function shareRefusal(t: TFunction, error: unknown): string | undefined {
  const code = errorCode(error);
  const detail = errorDetail(error) ?? '';
  if (code === 'SHARE_BEYOND_OWN_RIGHTS') {
    const permissions = /the role also carries (.+)$/u.exec(detail)?.[1];
    return permissions ? t('patterns.share.beyondRights', { permissions }) : t('patterns.share.emptyRole');
  }
  if (code === 'SHARE_BEYOND_OWN_END') {
    const date = new Date(/no later than (\S+)$/u.exec(detail)?.[1] ?? '');
    if (Number.isNaN(date.getTime())) return detail;
    return t('patterns.share.beyondEnd', {
      date,
      formatParams: { date: { dateStyle: 'medium', timeStyle: 'short' } },
    });
  }
  return undefined;
}

/**
 * Readable detail of a contract error (`common-v100.yaml#/components/schemas/Error`:
 * `code`, `message`, `reason`, `hint`). We prefer `reason` (the business cause) then `message`.
 * Never shown alone: it is a complement under a translated title.
 */
export function errorDetail(error: unknown): string | undefined {
  if (!(error instanceof ApiError)) return undefined;
  const body = (typeof error.body === 'object' && error.body !== null ? error.body : {}) as ContractError;
  const candidates = [body.reason, body.message, body.hint];
  const detail = candidates.find((value) => typeof value === 'string' && value.trim().length > 0);
  return typeof detail === 'string' ? detail : undefined;
}

/** Machine code of the contract error (`feature_disabled`, `project_not_found`…). */
export function errorCode(error: unknown): string | undefined {
  return error instanceof ApiError ? error.code : undefined;
}

/**
 * The warehouse that should answer does not run (ADR 0100): 409 when it is stopped, 503 while it starts.
 * Neither a wrong query nor a busy database: it has a title and a text of its own (`patterns.warehouse.*`).
 */
export function idleWarehouse(error: unknown): 'stopped' | 'starting' | undefined {
  const code = errorCode(error);
  if (code === 'DATAWAREHOUSE_STOPPED') return 'stopped';
  return code === 'DATAWAREHOUSE_STARTING' ? 'starting' : undefined;
}

/**
 * The caller may not read the data a query touches. `DATAWAREHOUSE_TABLE_FORBIDDEN`: they read some
 * tables, not one of these (the same answer when it does not exist). `UNAUTHORIZED`: they read none;
 * one that names a `/datawarehouse/…` permission is about the warehouse, not about a table.
 */
export function isDataReadRefusal(error: unknown): boolean {
  if (!(error instanceof ApiError)) return false;
  if (error.code === 'DATAWAREHOUSE_TABLE_FORBIDDEN') return error.status === 403;
  if (error.code !== 'UNAUTHORIZED') return false;
  if (error.status !== 400 && error.status !== 403) return false;
  return !errorDetail(error)?.includes('/datawarehouse/');
}

/**
 * Correlation reference of a SERVER failure (5xx, except 501 `feature_disabled` which is not an
 * outage): the `traceId` of the `ApiError` (`Error.traceId` body, otherwise `X-Request-Id` header).
 * It is what the user copies to support to find the request in the logs.
 * `undefined` on a 4xx (the cause is in the message) or while the API does not set it.
 */
export function errorReference(error: unknown): string | undefined {
  if (!(error instanceof ApiError) || error.status < 500 || error.status === 501) return undefined;
  return error.traceId;
}

/** Displayed form of a reference: its first 8 characters (the copied value stays whole). */
export const shortReference = (traceId: string): string => traceId.slice(0, 8);

/** The `Retry-After` of a 503/504, in seconds, if known. */
export function retryAfterSeconds(error: unknown): number | undefined {
  return error instanceof ApiError ? error.retryAfterSeconds : undefined;
}

/**
 * Translated description of a failure, for the banners of forms and wizards. Permission
 * refusal and busy database: the translated text ALONE (the contract `message` is a technical English
 * text); otherwise the contract reason, failing that the generic text.
 */
/**
 * Contract error codes that have a TRANSLATED text (`patterns.codes.<CODE>`): the contract
 * `message` is a technical English text, the real reason for a refusal deserves better. Adding a code
 * here is committing to translate it in fr AND in en.
 */
export const TRANSLATED_CODES = [
  'SECRET_MANAGED',
  'SECRET_INVALID',
  // 078272fc: cluster of a tenant (untrusted infrastructure) — job with a secret, relayed workload.
  'INFRASTRUCTURE_NOT_TRUSTED',
  'INFRASTRUCTURE_WORKLOAD_UNSUPPORTED',
  // ADR 0095: the tenant's external vault, on the secret screens (create, replace a value).
  'SECRET_STORE_UNAVAILABLE',
  'SECRET_STORE_DENIED',
  'SECRET_STORE_VALUE_MISSING',
  'SECRET_STORE_NOT_CONFIGURED',
  // ADR 0134: the end date of a role assignment.
  'ASSIGNMENT_EXPIRY_INVALID',
  'ASSIGNMENT_LAST_ADMINISTRATOR',
] as const;

/**
 * CONNECTION refusals (ADR 0071/0112): `CONNECTION_INVALID` and `CONNECTION_SECRET` each carry about
 * ten reasons in a single code; the server's English text names the cause. We recognize it by
 * a stable fragment of the message (the messages of `DataConnections` / `DataConnectionManager`) and return
 * the translated text `patterns.connectionRefusals.<key>`. Order = priority (most precise first); an
 * unknown cause keeps the server text. Adding a row means translating it in fr AND in en.
 */
export const CONNECTION_REFUSALS = [
  { code: 'CONNECTION_INVALID', contains: 'base_url must be https', key: 'baseUrlHttps' },
  { code: 'CONNECTION_INVALID', contains: 'token_url must be https', key: 'tokenUrl' },
  { code: 'CONNECTION_INVALID', contains: 'token_url is required', key: 'tokenUrlRequired' },
  { code: 'CONNECTION_INVALID', contains: 'client_id is required', key: 'clientIdRequired' },
  { code: 'CONNECTION_INVALID', contains: 'client_id must be printable', key: 'oauthId' },
  { code: 'CONNECTION_INVALID', contains: 'scope is required', key: 'scopeRequired' },
  { code: 'CONNECTION_INVALID', contains: 'scope takes', key: 'scopeLength' },
  { code: 'CONNECTION_INVALID', contains: 'scope must be space-separated', key: 'scopeToken' },
  { code: 'CONNECTION_INVALID', contains: 'token_subject is only for', key: 'subjectMode' },
  { code: 'CONNECTION_INVALID', contains: 'token_subject must be printable', key: 'oauthId' },
  { code: 'CONNECTION_INVALID', contains: 'auth_type none takes no secret_id', key: 'noneNoSecret' },
  { code: 'CONNECTION_INVALID', contains: 'auth_type must be one of', key: 'authType' },
  // ADR 0114, lot K3b: an identity with delegation tokens only serves an `hdfs` connection (`DataConnectionManager`).
  {
    code: 'CONNECTION_INVALID',
    contains: 'designates Hadoop delegation tokens',
    key: 'delegationTokensHdfsOnly',
  },
  { code: 'CONNECTION_SECRET', contains: 'is not bound to the API', key: 'secretApiHost' },
  { code: 'CONNECTION_SECRET', contains: 'is not bound to the project', key: 'secretProject' },
  { code: 'CONNECTION_SECRET', contains: 'is not bound to', key: 'secretHost' },
  { code: 'CONNECTION_SECRET', contains: 'belongs to a bucket', key: 'secretBucket' },
  { code: 'CONNECTION_SECRET', contains: 'cannot be read by the caller', key: 'secretUnreadable' },
  { code: 'CONNECTION_SECRET', contains: 'does not exist', key: 'secretMissing' },
  { code: 'CONNECTION_SECRET', contains: 'spans several lines', key: 'clientSecretLines' },
  { code: 'CONNECTION_SECRET', contains: 'neither a JSON key file nor a PEM', key: 'keyFormat' },
  { code: 'CONNECTION_SECRET', contains: 'has no private_key', key: 'keyNoPrivateKey' },
  { code: 'CONNECTION_SECRET', contains: 'unencrypted PEM PKCS#8', key: 'keyEncrypted' },
  { code: 'CONNECTION_SECRET', contains: 'not a readable RSA key', key: 'keyNotRsa' },
  { code: 'CONNECTION_SECRET', contains: 'RSA of 2048 bits', key: 'keySize' },
  { code: 'CONNECTION_SECRET', contains: 'issuer of the assertion is unknown', key: 'keyIssuer' },
  { code: 'CONNECTION_SECRET', contains: 'is not the client_email', key: 'clientEmail' },
] as const satisfies readonly { code: string; contains: string; key: string }[];

/** Key of a recognized refusal: literal, so that `t()` checks it against the translations. */
export type ConnectionRefusalKey = (typeof CONNECTION_REFUSALS)[number]['key'];

/** The connection refusal key recognized in this error, if there is one. */
export function connectionRefusal(error: unknown): ConnectionRefusalKey | undefined {
  if (!(error instanceof ApiError)) return undefined;
  const code = errorCode(error);
  const body = (typeof error.body === 'object' && error.body !== null ? error.body : {}) as ContractError;
  const texts = [body.reason, body.message, body.hint].filter(
    (value): value is string => typeof value === 'string',
  );
  return CONNECTION_REFUSALS.find(
    (refusal: (typeof CONNECTION_REFUSALS)[number]) =>
      refusal.code === code && texts.some((text) => text.includes(refusal.contains)),
  )?.key;
}

export function problemDescription(t: TFunction, kind: ProblemKind, error: unknown): string {
  const idle = idleWarehouse(error);
  if (idle) return t(`patterns.warehouse.${idle}.description`);
  if (kind === 'busy') {
    const seconds = retryAfterSeconds(error);
    return seconds === undefined
      ? t('patterns.states.busy.description')
      : t('patterns.states.busy.retryIn', { count: seconds });
  }
  const driver = missingDriver(t, error);
  if (driver) return driver;
  const share = shareRefusal(t, error);
  if (share) return share;
  const refusal = connectionRefusal(error);
  if (refusal) return t(`patterns.connectionRefusals.${refusal}`);
  const code = TRANSLATED_CODES.find((known) => known === errorCode(error));
  if (code) return t(`patterns.codes.${code}`);
  return (kind === 'forbidden' ? undefined : errorDetail(error)) ?? t(`patterns.states.${kind}.description`);
}

/** Translated title of a failure: that of its cause when it has one, otherwise that of its kind. */
export function problemTitle(t: TFunction, kind: ProblemKind, error: unknown): string {
  const idle = idleWarehouse(error);
  return idle ? t(`patterns.warehouse.${idle}.title`) : t(`patterns.states.${kind}.title`);
}
