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
 * REST client of the MCP server — one instance **per tenant and per session**.
 *
 * It relies on `apiRequest` of `@graal/api` (the console's mutator) so as not to rewrite the
 * call policy: URL construction, vendor media types, body reading, `ApiError`.
 *
 * One precaution is worth writing down in black and white: the mutator holds the tenant and the token in
 * **module** variables (`setCurrentTenant`, `setAccessToken`), which suits a single-user SPA
 * but not a server that serves several tenants. Here, these two variables are left empty forever
 * and the headers are passed explicitly on every call: the mutator does not overwrite them
 * (`if (tenant)` / `if (token)`). `test/isolation.test.ts` checks this invariant — if `@graal/api`
 * changes its policy, the test turns red.
 */

/**
 * `DELETE` is only called by a destructive tool, itself registered opt-in (ADR 0022);
 * `PUT` only by apply by name (`update_workflow`).
 */
export type ApiMethod = 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';

export type ApiCall = {
  method: ApiMethod;
  /** Contract path, already interpolated (e.g. `/jobs/abc/runs`). */
  path: string;
  query?: Record<string, unknown> | undefined;
  body?: unknown;
  /** `multipart/form-data` body already built: sent as is (the mutator sets the boundary). */
  form?: FormData | undefined;
  /** `blob` for a download (file, code archive); default: JSON or text. */
  responseType?: 'blob' | 'text' | undefined;
  /** Vendor media type of the body, e.g. `application/vnd.graal.systems.v1.job+json`. */
  contentType?: string | undefined;
  accept?: string | undefined;
  /**
   * Page cursor carried by the `X-Cursor` header (social timeline, `get_activities_from_timeline`).
   * A named field rather than a header dictionary: a tool must never be able to rewrite
   * `X-Tenant` or `Authorization`.
   */
  cursor?: string | undefined;
  /**
   * Project billed by the LLM gateway (`X-Graal-Project`, ADR 0080 §2) — a named field, for the
   * same reason as `cursor`. graal-api also uses it to apply an agent's policy on a path that
   * names no project.
   */
  project?: string | undefined;
  /**
   * Idempotency key (`Idempotency-Key`) of a run or job creation: a replay with the same key
   * returns the same resource (graal-api, 24 h). A named field, like `cursor` and `project`.
   */
  idempotencyKey?: string | undefined;
};

/** Replay header of an action approved by a human (`AgentPolicyWebFilter.APPROVAL_HEADER`). */
export const APPROVAL_HEADER = 'X-Graal-Approval';

/**
 * The action that graal-api froze for approval is THE tool's write request — never a preliminary
 * read nor the notification that follows (the replay must have the same fingerprint, and an
 * approval is used only once: set on the notification, it would be refused or consumed).
 */
function carriesApproval(call: { method: ApiMethod; path: string }): boolean {
  return call.method !== 'GET' && call.path !== '/notifications';
}

/**
 * A governance 202 (`approval_required`) becomes an `ApprovalRequiredError`. Otherwise, the body
 * read from a BUSINESS 202 is returned (the stream is consumed here): `createLowCodePreview` answers
 * 202 WITH the created preview (lot L07), which `call` puts back into `data`.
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
    // The mutator does not read the body of a 202 (`readBody`): it is still there.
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
 * `429 Too Many Requests` (debt 4, closed on 2026-10-06): a 429 says the request was NOT
 * processed, so replaying it duplicates nothing. The client waits for the announced `Retry-After`
 * (1 s if absent) and replays ONCE, provided the wait stays under this cap; beyond it, or if the
 * second attempt still answers 429, the error is passed up (`kind: rate_limited`, with
 * `retry_after_seconds`) and it is up to the agent — or whoever supervises it — to decide. Never a loop.
 */
export const MAX_RATE_LIMIT_WAIT_SECONDS = 10;

/** The wait before replaying after a 429, or `undefined` if there must be no replay. */
export function rateLimitWait(error: unknown): number | undefined {
  if (!(error instanceof ApiError) || error.status !== 429) return undefined;
  const seconds = error.retryAfterSeconds ?? 1;
  return seconds <= MAX_RATE_LIMIT_WAIT_SECONDS ? seconds : undefined;
}

const sleep = (seconds: number) => new Promise<void>((resolve) => setTimeout(resolve, seconds * 1000));

/** One attempt, then a single replay if the first one got a 429 with a reasonable delay. */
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
  /** Approval to present on the tool's FIRST write request (replay, ADR 0080 §6). */
  readonly #approval: string | undefined;
  #approvalSent = false;

  constructor(config: ServerConfig, tenant: TenantConfig, tokens: TokenSource, approval?: string) {
    this.#config = config;
    this.tenant = tenant;
    this.#tokens = tokens;
    this.#approval = approval;
    setApiBaseUrl(config.apiBaseUrl);
  }

  /** API base (`GRAAL_API_URL`, `/api/v1` included). */
  get apiBaseUrl(): string {
    return this.#config.apiBaseUrl;
  }

  /**
   * A client that replays an approved action: `X-Graal-Approval: <id>` goes out on its first write
   * request, and on that one only. Same tenant, same token.
   */
  withApproval(approvalId: string): GraalApiClient {
    return new GraalApiClient(this.#config, this.tenant, this.#tokens, approvalId);
  }

  /** The replay header, once, on the first write. */
  #approvalHeader(call: { method: ApiMethod; path: string }): Record<string, string> {
    if (!this.#approval || this.#approvalSent || !carriesApproval(call)) return {};
    this.#approvalSent = true;
    return { [APPROVAL_HEADER]: this.#approval };
  }

  async #headers(extra?: Record<string, string>): Promise<Record<string, string>> {
    const token = await this.#tokens.accessToken(this.tenant);
    // The `traceparent` of the current tool call (`src/telemetry.ts`): the SAME on all the
    // tool's requests, notification included. Outside a tool call, none.
    const traceparent = currentTraceparent();
    return {
      // The tenant comes from the session configuration, never from a tool argument.
      'X-Tenant': this.tenant.tenant,
      Authorization: `Bearer ${token}`,
      ...(traceparent ? { traceparent } : {}),
      ...extra,
    };
  }

  /**
   * `GRAAL_API_URL` (`/api/v1` prefix included): used to write the public URL of a webhook
   * (`create_trigger`). It is the address through which THIS server reaches the API — an external
   * sender may have to go through another one (public ingress), which the tool says.
   */
  get baseUrl(): string {
    return this.#config.apiBaseUrl;
  }

  /** Write identity (`owner`) of the session, or `undefined` for a user token. */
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
      // 401 only: the token is no longer any good (expired, client revoked). A 403 says the token
      // is VALID but lacks the permission — since backend debt 13 (2026-10-02), every RBAC refusal is
      // one, and dropping it would force a client_credentials on each refusal. Revocation of a role
      // (act 7b) is read on the next request, on the API side: the token has nothing to do with it.
      if (error instanceof ApiError && error.status === 401) {
        this.#tokens.invalidate(this.tenant.tenant);
      }
      // With `responseType: 'blob'`, the mutator ALSO returns the error body as a Blob: without
      // reading it back, a 501 `feature_disabled` would lose its `code` and pass for an outage.
      if (error instanceof ApiError && error.body instanceof Blob) {
        const text = await error.body.text();
        let body: unknown = text;
        try {
          body = text ? (JSON.parse(text) as unknown) : undefined;
        } catch {
          /* non-JSON body: kept as text */
        }
        throw new ApiError(error.status, body, undefined, error.retryAfterSeconds);
      }
      throw error;
    }
  }

  /**
   * Reads an SSE stream (`text/event-stream`) until it closes, `signal`, or `onMessage` returning
   * `true`. A non-2xx response throws the contract's `ApiError` (404, 429 with Retry-After, 501…).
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
        /* non-JSON body: kept as text */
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
      // Without awaiting: closing the stream must never hold back the tool's response.
      reader.cancel().catch(() => undefined);
    }
  }

  /** Binary download: returns the bytes and the response (`Content-Type`, `Content-Disposition` headers). */
  async bytes(call: Omit<ApiCall, 'responseType'>): Promise<{ bytes: Uint8Array; response: Response }> {
    const { data, response } = await this.call<Blob | undefined>({ ...call, responseType: 'blob' });
    return { bytes: data ? new Uint8Array(await data.arrayBuffer()) : new Uint8Array(), response };
  }

  /**
   * `multipart/form-data` request, which the mutator cannot produce (it serializes to JSON).
   * Only `upload_code` needs it (`POST /libraries`). `ApiError` remains the error shape.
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
    // The contract names the part "filename" (multipart schema of `uploadLibrary`).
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

/** Security invariant: the mutator's global variables are never used here. */
export function mutatorGlobalsAreUnset(): boolean {
  return getCurrentTenant() === '' && getAccessToken() === null;
}
