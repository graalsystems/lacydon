// SPDX-License-Identifier: Apache-2.0
/**
 * Classification des échecs d'appel API, partagée par TOUS les patterns.
 *
 * Règle 2 du CLAUDE.md racine : une fonction coupée répond **501 `feature_disabled`**, jamais 404.
 * Ce n'est donc pas un plantage mais une réponse légitime du contrat : les patterns l'affichent
 * comme « fonction indisponible », sans toast rouge et sans bouton « Réessayer ».
 */
import { ApiError } from '@graal/api';
import type { TFunction } from 'i18next';

export type ProblemKind = 'forbidden' | 'not-found' | 'unavailable' | 'busy' | 'error';

/**
 * `unavailable` = 501 (fonction coupée) · `busy` = 503/504 (base momentanément occupée ou lente :
 * réessayer a un sens, l'inverse du 501) · `forbidden` = 401/403 · `not-found` = 404.
 */
export function classifyError(error: unknown): ProblemKind {
  if (error instanceof ApiError) {
    if (error.status === 501) return 'unavailable';
    if (error.isBusy) return 'busy';
    if (error.status === 401 || error.status === 403) return 'forbidden';
    if (error.status === 404) return 'not-found';
  }
  return 'error';
}

/** Vrai seulement pour le 501 `feature_disabled` du contrat (pas pour un 501 nu). */
export function isFeatureDisabled(error: unknown): boolean {
  return error instanceof ApiError && error.isFeatureDisabled;
}

type ContractError = { code?: unknown; message?: unknown; reason?: unknown; hint?: unknown };

/**
 * Détail lisible d'une erreur du contrat (`common-v100.yaml#/components/schemas/Error` :
 * `code`, `message`, `reason`, `hint`). On préfère `reason` (la cause métier) puis `message`.
 * Jamais affiché seul : c'est un complément sous un titre traduit.
 */
export function errorDetail(error: unknown): string | undefined {
  if (!(error instanceof ApiError)) return undefined;
  const body = (typeof error.body === 'object' && error.body !== null ? error.body : {}) as ContractError;
  const candidates = [body.reason, body.message, body.hint];
  const detail = candidates.find((value) => typeof value === 'string' && value.trim().length > 0);
  return typeof detail === 'string' ? detail : undefined;
}

/** Code machine de l'erreur du contrat (`feature_disabled`, `project_not_found`…). */
export function errorCode(error: unknown): string | undefined {
  return error instanceof ApiError ? error.code : undefined;
}

/**
 * Référence de corrélation d'un échec SERVEUR (5xx, hors 501 `feature_disabled` qui n'est pas une
 * panne) : le `traceId` de l'`ApiError` (corps `Error.traceId`, sinon en-tête `X-Request-Id`).
 * C'est ce que l'utilisateur recopie au support pour retrouver la requête dans les journaux.
 * `undefined` sur un 4xx (la cause est dans le message) ou tant que l'API ne la pose pas.
 */
export function errorReference(error: unknown): string | undefined {
  if (!(error instanceof ApiError) || error.status < 500 || error.status === 501) return undefined;
  return error.traceId;
}

/** Forme affichée d'une référence : ses 8 premiers caractères (la valeur copiée reste entière). */
export const shortReference = (traceId: string): string => traceId.slice(0, 8);

/** Le `Retry-After` d'un 503/504, en secondes, s'il est connu. */
export function retryAfterSeconds(error: unknown): number | undefined {
  return error instanceof ApiError ? error.retryAfterSeconds : undefined;
}

/**
 * Description traduite d'un échec, pour les bannières des formulaires et des assistants. Refus de
 * droit et base occupée : le texte traduit SEUL (le `message` du contrat est un texte anglais
 * technique) ; sinon la raison du contrat, à défaut le texte générique.
 */
/**
 * Codes d'erreur du contrat qui ont un texte TRADUIT (`patterns.codes.<CODE>`) : le `message` du
 * contrat est un texte anglais technique, la raison réelle d'un refus mérite mieux. Ajouter un code
 * ici, c'est s'engager à le traduire en fr ET en en.
 */
export const TRANSLATED_CODES = [
  'SECRET_MANAGED',
  'SECRET_INVALID',
  // 078272fc : cluster d'un locataire (infrastructure non fiable) — job à secret, charge relayée.
  'INFRASTRUCTURE_NOT_TRUSTED',
  'INFRASTRUCTURE_WORKLOAD_UNSUPPORTED',
  // ADR 0095 : le coffre externe du locataire, sur les écrans des secrets (créer, remplacer une valeur).
  'SECRET_STORE_UNAVAILABLE',
  'SECRET_STORE_DENIED',
  'SECRET_STORE_VALUE_MISSING',
  'SECRET_STORE_NOT_CONFIGURED',
] as const;

/**
 * Refus de CONNEXION (ADR 0071/0112) : `CONNECTION_INVALID` et `CONNECTION_SECRET` portent chacun une
 * dizaine de raisons dans un seul code ; le texte anglais du serveur en nomme la cause. On la reconnaît à
 * un fragment stable du message (les messages de `DataConnections` / `DataConnectionManager`) et on rend
 * le texte traduit `patterns.connectionRefusals.<clé>`. Ordre = priorité (le plus précis d'abord) ; une
 * cause inconnue garde le texte du serveur. Ajouter une ligne, c'est la traduire en fr ET en en.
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
  // ADR 0114, lot K3b : une identité à jetons de délégation ne sert qu'une connexion `hdfs` (`DataConnectionManager`).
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

/** Clé d'un refus reconnu : littérale, pour que `t()` la vérifie contre les traductions. */
export type ConnectionRefusalKey = (typeof CONNECTION_REFUSALS)[number]['key'];

/** La clé de refus de connexion reconnue dans cette erreur, s'il y en a une. */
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
  if (kind === 'busy') {
    const seconds = retryAfterSeconds(error);
    return seconds === undefined
      ? t('patterns.states.busy.description')
      : t('patterns.states.busy.retryIn', { count: seconds });
  }
  const refusal = connectionRefusal(error);
  if (refusal) return t(`patterns.connectionRefusals.${refusal}`);
  const code = TRANSLATED_CODES.find((known) => known === errorCode(error));
  if (code) return t(`patterns.codes.${code}`);
  return (kind === 'forbidden' ? undefined : errorDetail(error)) ?? t(`patterns.states.${kind}.description`);
}
