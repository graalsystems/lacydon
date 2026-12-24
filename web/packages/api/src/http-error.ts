// SPDX-License-Identifier: Apache-2.0
/** Normalized HTTP error: the backend's `problem+json` body is exposed as is. */
export class ApiError extends Error {
  readonly status: number;
  readonly code: string | undefined;
  readonly body: unknown;
  /**
   * `Retry-After` of the response, in seconds ("seconds" form or "HTTP date" form), when the
   * server sets one: 503 `DATABASE_BUSY` / 504 `DATABASE_TIMEOUT` since 2eb44025.
   */
  readonly retryAfterSeconds: number | undefined;
  /**
   * Correlation identifier of the request on the server side, for the reference shown to
   * the user: optional `traceId` field of the `Error` body (`common-v100.yaml`), otherwise the
   * `X-Request-Id` header of the response. `undefined` as long as the API sets neither.
   */
  readonly traceId: string | undefined;

  /**
   * `requestId`: value of the `X-Request-Id` header, when the caller has the response at hand.
   * The body's `traceId` takes precedence: it is the one the server logged with the error.
   */
  constructor(
    status: number,
    body: unknown,
    message?: string,
    retryAfterSeconds?: number,
    requestId?: string | null,
  ) {
    super(message ?? `HTTP ${status}`);
    this.name = 'ApiError';
    this.status = status;
    this.body = body;
    this.retryAfterSeconds = retryAfterSeconds;
    this.traceId = bodyTraceId(body) ?? (requestId?.trim() || undefined);
    this.code =
      typeof body === 'object' &&
      body !== null &&
      'code' in body &&
      typeof (body as { code: unknown }).code === 'string'
        ? (body as { code: string }).code
        : undefined;
  }

  /** Database momentarily busy or slow: 503 / 504, to be retried (the opposite of a 501). */
  get isBusy(): boolean {
    return this.status === 503 || this.status === 504;
  }

  /** A disabled feature answers 501 `feature_disabled` (rule 2 of CLAUDE.md), never 404. */
  get isFeatureDisabled(): boolean {
    return this.status === 501 && this.code === 'feature_disabled';
  }
}

function bodyTraceId(body: unknown): string | undefined {
  if (typeof body !== 'object' || body === null || !('traceId' in body)) return undefined;
  const value = (body as { traceId: unknown }).traceId;
  return typeof value === 'string' && value.trim().length > 0 ? value.trim() : undefined;
}

/** `Retry-After` → seconds (≥ 0, integers); `undefined` if absent or unreadable. */
export function parseRetryAfter(
  value: string | null | undefined,
  now: number = Date.now(),
): number | undefined {
  if (!value) return undefined;
  const trimmed = value.trim();
  if (/^\d+$/u.test(trimmed)) return Number(trimmed);
  const date = Date.parse(trimmed);
  if (Number.isNaN(date)) return undefined;
  return Math.max(0, Math.ceil((date - now) / 1000));
}
