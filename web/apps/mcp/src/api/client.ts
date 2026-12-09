// SPDX-License-Identifier: Apache-2.0
import {
  ApiError,
  apiRequest,
  getAccessToken,
  getCurrentTenant,
  parseRetryAfter,
  setApiBaseUrl,
} from '@graal/api';
import { createSseParser, type SseMessage } from './sse.ts';
import type { ServerConfig, TenantConfig } from '../config.ts';
import type { TokenSource } from '../auth/token.ts';
import { currentTraceparent } from '../telemetry.ts';
import { ApprovalRequiredError, isApprovalRequired } from './errors.ts';

/**
 * Client REST du serveur MCP — une instance **par tenant et par session**.
 *
 * Il s'appuie sur `apiRequest` de `@graal/api` (le mutator de la console) pour ne pas réécrire la
 * politique d'appel : construction d'URL, media types propriétaires, lecture du corps, `ApiError`.
 *
 * Une précaution vaut d'être écrite noir sur blanc : le mutator porte le tenant et le jeton dans
 * des variables **de module** (`setCurrentTenant`, `setAccessToken`), ce qui convient à une SPA
 * mono-utilisateur mais pas à un serveur qui sert plusieurs tenants. Ici, ces deux variables sont
 * laissées vides pour toujours et les en-têtes sont passés explicitement à chaque appel : le
 * mutator ne les écrase pas (`if (tenant)` / `if (token)`). `test/isolation.test.ts` vérifie cet
 * invariant — si `@graal/api` change de politique, le test devient rouge.
 */

/**
 * `DELETE` n'est appelé que par un outil destructif, lui-même enregistré sur option (ADR 0022) ;
 * `PUT` que par l'apply par nom (`update_workflow`).
 */
export type ApiMethod = 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';

export type ApiCall = {
  method: ApiMethod;
  /** Chemin du contrat, déjà interpolé (ex. `/jobs/abc/runs`). */
  path: string;
  query?: Record<string, unknown> | undefined;
  body?: unknown;
  /** Corps `multipart/form-data` déjà construit : envoyé tel quel (le mutator pose la frontière). */
  form?: FormData | undefined;
  /** `blob` pour un téléchargement (fichier, archive de code) ; défaut : JSON ou texte. */
  responseType?: 'blob' | 'text' | undefined;
  /** Media type propriétaire du corps, ex. `application/vnd.graal.systems.v1.job+json`. */
  contentType?: string | undefined;
  accept?: string | undefined;
  /**
   * Curseur de page porté par l'en-tête `X-Cursor` (timeline sociale, `get_activities_from_timeline`).
   * Un champ nommé plutôt qu'un dictionnaire d'en-têtes : un outil ne doit jamais pouvoir réécrire
   * `X-Tenant` ni `Authorization`.
   */
  cursor?: string | undefined;
  /**
   * Projet facturé par la passerelle LLM (`X-Graal-Project`, ADR 0080 §2) — un champ nommé, pour la
   * même raison que `cursor`. graal-api s'en sert aussi pour appliquer la politique d'un agent sur
   * un chemin qui ne nomme pas de projet.
   */
  project?: string | undefined;
  /**
   * Clé d'idempotence (`Idempotency-Key`) d'une création de run ou de job : un rejeu avec la même clé
   * rend la même ressource (graal-api, 24 h). Un champ nommé, comme `cursor` et `project`.
   */
  idempotencyKey?: string | undefined;
};

/** En-tête de rejeu d'une action validée par un humain (`AgentPolicyWebFilter.APPROVAL_HEADER`). */
export const APPROVAL_HEADER = 'X-Graal-Approval';

/**
 * L'action que graal-api a figée pour validation est LA requête d'écriture de l'outil — jamais une
 * lecture préalable ni la notification qui suit (le rejeu doit avoir la même empreinte, et une
 * validation ne sert qu'une fois : posée sur la notification, elle serait refusée ou consommée).
 */
function carriesApproval(call: { method: ApiMethod; path: string }): boolean {
  return call.method !== 'GET' && call.path !== '/notifications';
}

/**
 * Un 202 de la gouvernance (`approval_required`) devient une `ApprovalRequiredError`. Sinon, le corps
 * relu d'un 202 MÉTIER est rendu (le flux est consommé ici) : `createLowCodePreview` répond 202 AVEC
 * l'aperçu créé (lot L07), que `call` remet en `data`.
 */
async function rejectPendingApproval(
  response: Response,
  method: ApiMethod,
  path: string,
  parsed?: unknown,
): Promise<unknown> {
  if (response.status !== 202) return undefined;
  let body = parsed;
  if (body === undefined && !response.bodyUsed) {
    // Le mutator ne lit pas le corps d'un 202 (`readBody`) : il est encore là.
    const text = await response.text().catch(() => '');
    try {
      body = text ? (JSON.parse(text) as unknown) : undefined;
    } catch {
      body = undefined;
    }
  }
  if (isApprovalRequired(body)) throw new ApprovalRequiredError(body, method, path);
  return body;
}

export type ApiResult<T> = { data: T; response: Response };

/**
 * `429 Too Many Requests` (dette 4, fermée le 2026-10-06) : un 429 dit que la requête n'a PAS été
 * traitée, la rejouer ne double rien. Le client attend le `Retry-After` annoncé (1 s s'il est absent)
 * et rejoue UNE fois, à condition que l'attente tienne sous ce plafond ; au-delà, ou si le second
 * essai répond encore 429, l'erreur remonte (`kind: rate_limited`, avec `retry_after_seconds`) et
 * c'est à l'agent — ou à qui le supervise — de décider. Jamais de boucle.
 */
export const MAX_RATE_LIMIT_WAIT_SECONDS = 10;

/** L'attente avant le rejeu d'un 429, ou `undefined` s'il ne faut pas rejouer. */
export function rateLimitWait(error: unknown): number | undefined {
  if (!(error instanceof ApiError) || error.status !== 429) return undefined;
  const seconds = error.retryAfterSeconds ?? 1;
  return seconds <= MAX_RATE_LIMIT_WAIT_SECONDS ? seconds : undefined;
}

const sleep = (seconds: number) => new Promise<void>((resolve) => setTimeout(resolve, seconds * 1000));

/** Un essai, puis un seul rejeu si le premier a reçu un 429 au délai raisonnable. */
async function withRateLimitRetry<T>(attempt: () => Promise<T>): Promise<T> {
  try {
    return await attempt();
  } catch (error) {
    const wait = rateLimitWait(error);
    if (wait === undefined) throw error;
    await sleep(wait);
    return attempt();
  }
}

export class GraalApiClient {
  readonly tenant: TenantConfig;
  readonly #config: ServerConfig;
  readonly #tokens: TokenSource;
  /** Validation à présenter sur la PREMIÈRE requête d'écriture de l'outil (rejeu, ADR 0080 §6). */
  readonly #approval: string | undefined;
  #approvalSent = false;

  constructor(config: ServerConfig, tenant: TenantConfig, tokens: TokenSource, approval?: string) {
    this.#config = config;
    this.tenant = tenant;
    this.#tokens = tokens;
    this.#approval = approval;
    setApiBaseUrl(config.apiBaseUrl);
  }

  /** Base de l'API (`GRAAL_API_URL`, `/api/v1` compris). */
  get apiBaseUrl(): string {
    return this.#config.apiBaseUrl;
  }

  /**
   * Un client qui rejoue une action validée : `X-Graal-Approval: <id>` part sur sa première requête
   * d'écriture, et sur elle seule. Même tenant, même jeton.
   */
  withApproval(approvalId: string): GraalApiClient {
    return new GraalApiClient(this.#config, this.tenant, this.#tokens, approvalId);
  }

  /** L'en-tête de rejeu, une fois, sur la première écriture. */
  #approvalHeader(call: { method: ApiMethod; path: string }): Record<string, string> {
    if (!this.#approval || this.#approvalSent || !carriesApproval(call)) return {};
    this.#approvalSent = true;
    return { [APPROVAL_HEADER]: this.#approval };
  }

  async #headers(extra?: Record<string, string>): Promise<Record<string, string>> {
    const token = await this.#tokens.accessToken(this.tenant);
    // Le `traceparent` de l'appel d'outil en cours (`src/telemetry.ts`) : le MÊME sur toutes les
    // requêtes de l'outil, notification comprise. Hors d'un appel d'outil, aucun.
    const traceparent = currentTraceparent();
    return {
      // Le tenant vient de la configuration de la session, jamais d'un argument d'outil.
      'X-Tenant': this.tenant.tenant,
      Authorization: `Bearer ${token}`,
      ...(traceparent ? { traceparent } : {}),
      ...extra,
    };
  }

  /**
   * `GRAAL_API_URL` (préfixe `/api/v1` compris) : sert à écrire l'URL publique d'un webhook
   * (`create_trigger`). C'est l'adresse par laquelle CE serveur joint l'API — un émetteur externe
   * peut devoir passer par une autre (ingress public), ce que l'outil dit.
   */
  get baseUrl(): string {
    return this.#config.apiBaseUrl;
  }

  /** Identité d'écriture (`owner`) de la session, ou `undefined` pour un jeton d'utilisateur. */
  principal(): Promise<string | undefined> {
    return this.#tokens.principal(this.tenant);
  }

  async call<T>(call: ApiCall): Promise<ApiResult<T>> {
    const headers = await this.#headers({
      ...(call.accept ? { Accept: call.accept } : {}),
      ...(call.contentType ? { 'Content-Type': call.contentType } : {}),
      ...(call.cursor ? { 'X-Cursor': call.cursor } : {}),
      ...(call.project ? { 'X-Graal-Project': call.project } : {}),
      ...(call.idempotencyKey ? { 'Idempotency-Key': call.idempotencyKey } : {}),
      ...this.#approvalHeader(call),
    });
    try {
      const result = await withRateLimitRetry(() =>
        apiRequest<T>({
          url: call.path,
          method: call.method,
          params: call.query,
          ...(call.body === undefined ? {} : { data: call.body }),
          ...(call.form === undefined ? {} : { body: call.form }),
          ...(call.responseType === undefined ? {} : { responseType: call.responseType }),
          headers,
        }),
      );
      const accepted = await rejectPendingApproval(result.response, call.method, call.path);
      if (result.data === undefined && accepted !== undefined) return { ...result, data: accepted as T };
      return result;
    } catch (error) {
      // 401 seulement : le jeton n'a plus de valeur (expiré, client révoqué). Un 403 dit que le jeton
      // est BON mais sans le droit — depuis la dette 13 du backend (2026-10-02), chaque refus RBAC en
      // est un, et le jeter forcerait un client_credentials à chaque refus. La révocation d'un rôle
      // (acte 7b) se lit à la requête suivante, côté API : le jeton n'y est pour rien.
      if (error instanceof ApiError && error.status === 401) {
        this.#tokens.invalidate(this.tenant.tenant);
      }
      // En `responseType: 'blob'`, le mutator rend AUSSI le corps d'erreur en Blob : sans le
      // relire, un 501 `feature_disabled` perdrait son `code` et passerait pour une panne.
      if (error instanceof ApiError && error.body instanceof Blob) {
        const text = await error.body.text();
        let body: unknown = text;
        try {
          body = text ? (JSON.parse(text) as unknown) : undefined;
        } catch {
          /* corps non JSON : gardé en texte */
        }
        throw new ApiError(error.status, body, undefined, error.retryAfterSeconds);
      }
      throw error;
    }
  }

  /**
   * Lit un flux SSE (`text/event-stream`) jusqu'à sa fermeture, `signal` ou `onMessage` qui rend
   * `true`. Une réponse non 2xx lève l'`ApiError` du contrat (404, 429 avec Retry-After, 501…).
   */
  async stream(
    path: string,
    options: {
      signal: AbortSignal;
      lastEventId?: string | undefined;
      onMessage: (message: SseMessage) => boolean | void;
    },
  ): Promise<void> {
    const headers = await this.#headers({
      Accept: 'text/event-stream',
      ...(options.lastEventId ? { 'Last-Event-ID': options.lastEventId } : {}),
    });
    const response = await fetch(`${this.#config.apiBaseUrl}${path}`, {
      method: 'GET',
      headers,
      signal: options.signal,
      credentials: 'omit',
    });
    if (!response.ok || !response.body) {
      if (response.status === 401) this.#tokens.invalidate(this.tenant.tenant);
      const text = await response.text().catch(() => '');
      let body: unknown = text;
      try {
        body = text ? (JSON.parse(text) as unknown) : undefined;
      } catch {
        /* corps non JSON : gardé en texte */
      }
      throw new ApiError(
        response.status,
        body,
        undefined,
        parseRetryAfter(response.headers.get('Retry-After')),
      );
    }
    const reader = response.body.getReader();
    const decoder = new TextDecoder();
    let stop = false;
    const parse = createSseParser((message) => {
      if (!stop && options.onMessage(message) === true) stop = true;
    });
    try {
      while (!stop) {
        const { done, value } = await reader.read();
        if (done) break;
        parse(decoder.decode(value, { stream: true }));
      }
      if (!stop) parse(decoder.decode());
    } finally {
      // Sans attendre : la fermeture du flux ne doit jamais retenir la réponse de l'outil.
      reader.cancel().catch(() => undefined);
    }
  }

  /** Téléchargement binaire : rend les octets et la réponse (en-têtes `Content-Type`, `Content-Disposition`). */
  async bytes(call: Omit<ApiCall, 'responseType'>): Promise<{ bytes: Uint8Array; response: Response }> {
    const { data, response } = await this.call<Blob | undefined>({ ...call, responseType: 'blob' });
    return { bytes: data ? new Uint8Array(await data.arrayBuffer()) : new Uint8Array(), response };
  }

  /**
   * Requête `multipart/form-data`, que le mutator ne sait pas produire (il sérialise en JSON).
   * Seul `upload_code` en a besoin (`POST /libraries`). `ApiError` reste la forme d'erreur.
   */
  async upload<T>(
    path: string,
    filename: string,
    content: Uint8Array<ArrayBuffer>,
    accept: string,
  ): Promise<T> {
    const headers = await this.#headers({
      Accept: accept,
      ...this.#approvalHeader({ method: 'POST', path }),
    });
    const form = new FormData();
    // Le contrat nomme la partie « filename » (schéma multipart de `uploadLibrary`).
    form.append('filename', new Blob([content], { type: 'application/octet-stream' }), filename);

    return withRateLimitRetry(async () => {
      const response = await fetch(`${this.#config.apiBaseUrl}${path}`, {
        method: 'POST',
        headers,
        body: form,
        credentials: 'omit',
      });
      const text = await response.text();
      const payload =
        text && /\bjson\b/.test(response.headers.get('Content-Type') ?? '') ? JSON.parse(text) : text;
      await rejectPendingApproval(response, 'POST', path, payload);
      if (!response.ok) {
        if (response.status === 401) this.#tokens.invalidate(this.tenant.tenant);
        throw new ApiError(
          response.status,
          payload,
          undefined,
          parseRetryAfter(response.headers.get('Retry-After')),
        );
      }
      return payload as T;
    });
  }
}

/** Invariant de sécurité : les variables globales du mutator ne sont jamais utilisées ici. */
export function mutatorGlobalsAreUnset(): boolean {
  return getCurrentTenant() === '' && getAccessToken() === null;
}
