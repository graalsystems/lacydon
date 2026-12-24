// SPDX-License-Identifier: Apache-2.0
import { ApiError, apiFetch, getAccessToken, getCurrentTenant } from '@graal/api';

/**
 * Error report from the console to `POST /client-errors` (`reportClientError`) — the API **of the
 * deployment itself** (first-party), never a third party: graal-api logs and counts, nothing goes
 * to the vendor. The website's "no telemetry" promise holds.
 *
 * What is sent: the kind (`render`: error boundary; `query` / `mutation`: `onError` of the
 * React Query caches), a message, the stack, the route PATH (never the query string nor the fragment), the user
 * agent, the API correlation reference and the console version. **Never any data
 * typed in**: from an API error, only the status and code are sent (`HTTP 500 INTERNAL_ERROR`), not the
 * server message, which may quote a value sent.
 *
 * Guardrails:
 * - nothing without a session (the entry point is authenticated);
 * - only what is an outage: a render that throws, 5xx other than 501, network failure — not a refusal (4xx),
 *   not a disabled feature (501), not a busy database (503/504, already retried and shown);
 * - deduplication (same kind, same message, same first stack line: a single send per session);
 * - batching: sends go out `DEBOUNCE_MS` after the last report, one after the other;
 * - cap per tab session (`MAX_PER_SESSION`, counted in `sessionStorage`, a reload does not
 *   reset it);
 * - **never in a loop**: the send does not go through React Query (its failures reach no `onError`),
 *   never reports anything itself, and stops for the session at the first 429 or 501, or after
 *   `MAX_FAILURES` failures.
 *
 * In MSW mocks, the request is served by `src/mocks/client-errors-handlers.ts`: nothing leaves the
 * browser.
 */
export type ClientErrorKind = 'render' | 'query' | 'mutation' | 'other';

export type ClientErrorReport = {
  kind: ClientErrorKind;
  message: string;
  stack?: string;
  route?: string;
  userAgent?: string;
  traceId?: string;
  release?: string;
};

export const DEBOUNCE_MS = 2000;
export const MAX_PER_SESSION = 20;
export const MAX_FAILURES = 3;
const MAX_MESSAGE = 300;
const MAX_STACK = 4000;
const MAX_QUEUE = 10;
const SENT_KEY = 'graal.client-errors.sent';

type Send = (report: ClientErrorReport) => Promise<unknown>;
type Storage = Pick<globalThis.Storage, 'getItem' | 'setItem'>;

export type ReporterOptions = {
  send?: Send;
  /** Is an authenticated session published to `@graal/api`? */
  canSend?: () => boolean;
  storage?: () => Storage | undefined;
  route?: () => string | undefined;
  userAgent?: () => string | undefined;
  release?: string;
  debounceMs?: number;
};

/** A query string or a fragment stuck to a word: removed, the `:line:column` of a stack frame kept. */
const QUERY = /(?<=[\w/.~%-])[?#][^\s'"()<>[\]]+?((?::\d+){1,2})?(?=[\s'"()<>[\]]|$)/gu;
const TRACE_ID = /^[A-Za-z0-9._:-]{1,128}$/u;

export function stripQueries(value: string): string {
  return value.replace(QUERY, '$1');
}

function clip(value: string, max: number): string {
  return value.length <= max ? value : `${value.slice(0, max)}…`;
}

/** The version in the format accepted by the API (`[A-Za-z0-9._+-]{1,64}`). */
export function toRelease(version: string): string | undefined {
  const cleaned = version.replace(/[^A-Za-z0-9._+-]/gu, '-').slice(0, 64);
  return cleaned || undefined;
}

/** What deserves a report: an outage, not a refusal nor a disabled feature. */
export function isReportable(kind: ClientErrorKind, error: unknown): boolean {
  if (error instanceof ApiError) return error.status >= 500 && error.status !== 501 && !error.isBusy;
  // A canceled request (navigation, unmount) is not an outage.
  if (error instanceof DOMException && error.name === 'AbortError') return false;
  return kind === 'render' || error instanceof Error;
}

function describe(error: unknown): { message: string; stack?: string; traceId?: string } {
  if (error instanceof ApiError) {
    const traceId = error.traceId && TRACE_ID.test(error.traceId) ? error.traceId : undefined;
    return {
      message: `HTTP ${error.status}${error.code ? ` ${error.code}` : ''}`,
      ...(traceId ? { traceId } : {}),
    };
  }
  if (error instanceof Error) {
    const message = `${error.name}: ${error.message}`;
    return { message, ...(error.stack ? { stack: error.stack } : {}) };
  }
  return { message: typeof error === 'string' ? error : 'Non-Error thrown' };
}

export function createClientErrorReporter(options: ReporterOptions = {}) {
  const send: Send = options.send ?? (() => Promise.resolve());
  const canSend = options.canSend ?? (() => true);
  const storage = options.storage ?? (() => undefined);
  const debounceMs = options.debounceMs ?? DEBOUNCE_MS;
  const seen = new Set<string>();
  const queue: ClientErrorReport[] = [];
  let timer: ReturnType<typeof setTimeout> | undefined;
  let failures = 0;
  let stopped = false;
  let flushing = false;

  const sentCount = (): number => {
    try {
      return Number(storage()?.getItem(SENT_KEY) ?? 0) || 0;
    } catch {
      return 0;
    }
  };
  const countSent = (): void => {
    try {
      storage()?.setItem(SENT_KEY, String(sentCount() + 1));
    } catch {
      // Storage unavailable (private browsing): the cap then applies only to the tab.
    }
  };
  let sentHere = 0;
  const underCap = () => Math.max(sentCount(), sentHere) < MAX_PER_SESSION;

  async function flush(): Promise<void> {
    timer = undefined;
    if (flushing) return;
    flushing = true;
    try {
      while (queue.length > 0 && !stopped && underCap() && canSend()) {
        const report = queue.shift()!;
        try {
          await send(report);
          sentHere += 1;
          countSent();
          failures = 0;
        } catch (error) {
          // A 429 (rate) or a 501 (disabled feature) will not change before the end of the session.
          if (error instanceof ApiError && (error.status === 429 || error.status === 501)) stopped = true;
          failures += 1;
          if (failures >= MAX_FAILURES) stopped = true;
        }
      }
    } finally {
      flushing = false;
      // Stopped, cap reached or session lost: what remains will not be sent.
      queue.length = 0;
    }
  }

  function report(kind: ClientErrorKind, error: unknown): void {
    if (stopped || !isReportable(kind, error) || !canSend() || !underCap()) return;
    const described = describe(error);
    const message = clip(stripQueries(described.message), MAX_MESSAGE);
    const stack = described.stack ? clip(stripQueries(described.stack), MAX_STACK) : undefined;
    const key = `${kind}|${message}|${stack?.split('\n', 2)[1] ?? ''}`;
    if (seen.has(key) || queue.length >= MAX_QUEUE) return;
    seen.add(key);
    const route = options.route?.();
    const userAgent = options.userAgent?.();
    queue.push({
      kind,
      message,
      ...(stack ? { stack } : {}),
      ...(route ? { route } : {}),
      ...(userAgent ? { userAgent: userAgent.slice(0, 512) } : {}),
      ...(described.traceId ? { traceId: described.traceId } : {}),
      ...(options.release ? { release: options.release } : {}),
    });
    if (timer !== undefined) clearTimeout(timer);
    timer = setTimeout(() => void flush(), debounceMs);
  }

  return { report, flush };
}

const safeSessionStorage = (): Storage | undefined => {
  try {
    return typeof sessionStorage === 'undefined' ? undefined : sessionStorage;
  } catch {
    return undefined;
  }
};

let reporter: ReturnType<typeof createClientErrorReporter> | undefined;

/** The application's reporter: sends to graal-api through the mutator (token and `X-Tenant` included). */
function appReporter() {
  reporter ??= createClientErrorReporter({
    send: (report) =>
      apiFetch({ url: '/client-errors', method: 'POST', data: report, resource: 'clienterror' }),
    canSend: () => Boolean(getAccessToken() && getCurrentTenant()),
    storage: safeSessionStorage,
    route: () => (typeof window === 'undefined' ? undefined : window.location.pathname.slice(0, 256)),
    userAgent: () => (typeof navigator === 'undefined' ? undefined : navigator.userAgent),
    release: toRelease(__APP_VERSION__),
  });
  return reporter;
}

/** Reports an error to graal-api (see the file header). Never throws. */
export function reportClientError(kind: ClientErrorKind, error: unknown): void {
  try {
    appReporter().report(kind, error);
  } catch {
    // Reporting an error must never cause another one.
  }
}
