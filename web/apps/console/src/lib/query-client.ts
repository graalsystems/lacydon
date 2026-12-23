// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { MutationCache, QueryCache, QueryClient } from '@tanstack/react-query';
import { toast } from 'sonner';
import {
  classifyError,
  errorReference,
  problemDescription,
  shortReference,
} from '@/components/patterns/errors';
import i18n from '@/i18n';
import { reportClientError, type ClientErrorKind } from '@/lib/client-errors';

/**
 * Retries: a READ is retried once — except refusal, absence and disabled feature,
 * which will not change; on 503/504 (busy database), after the `Retry-After` (10 s at most). A
 * WRITE is never retried automatically: replaying it in a loop on a saturated database makes it worse, and
 * a replayed POST can create twice. The screen says "try again" (`patterns.states.busy`).
 */
export const queryClientOptions = {
  queries: {
    staleTime: 30_000,
    refetchOnWindowFocus: false,
    retry: (failures: number, error: unknown) =>
      failures < 1 && !(error instanceof ApiError && [401, 403, 404, 501].includes(error.status)),
    retryDelay: (attempt: number, error: unknown) =>
      error instanceof ApiError && error.isBusy && error.retryAfterSeconds !== undefined
        ? Math.min(error.retryAfterSeconds, 10) * 1000
        : Math.min(1000 * 2 ** attempt, 10_000),
  },
  mutations: { retry: false },
} as const;

/**
 * `meta.errorToast` (query or mutation): report the failure through a translated toast, with the
 * correlation reference of a server error. **On request only**, so as not to duplicate anything:
 * - a query already shows its failure on screen (`ResourceState`, which itself displays the
 *   reference when `error` is passed to it);
 * - a mutation already reports itself (`onError` + `toast.error`, or the banner of
 *   `ResourceForm` / `Wizard`).
 * The flag is for the calls whose failure nobody displays (background read, "fire and forget"
 * action).
 */
declare module '@tanstack/react-query' {
  interface Register {
    queryMeta: { errorToast?: boolean };
    mutationMeta: { errorToast?: boolean };
  }
}

/** Toast of a failure reported through `meta.errorToast`; a 501 `feature_disabled` is not an outage. */
export function reportError(error: unknown, id?: string): void {
  const kind = classifyError(error);
  if (kind === 'unavailable') return;
  const reference = errorReference(error);
  toast.error(problemDescription(i18n.t, kind, error), {
    ...(id ? { id } : {}),
    ...(reference
      ? { description: `${i18n.t('patterns.reference.label')} ${shortReference(reference)}` }
      : {}),
  });
}

/**
 * `report`: the failure also goes to graal-api (`POST /client-errors`, `lib/client-errors.ts`), which
 * keeps only outages (5xx other than 501, network) and bounds everything — rate, duplicates, cap per session.
 * Replaceable in tests.
 */
export function createQueryClient(
  report: (kind: ClientErrorKind, error: unknown) => void = reportClientError,
): QueryClient {
  return new QueryClient({
    defaultOptions: queryClientOptions,
    queryCache: new QueryCache({
      onError: (error, query) => {
        report('query', error);
        // `id` = the query: a repeated failure (periodic refresh) replaces its toast.
        if (query.meta?.errorToast) reportError(error, `query:${query.queryHash}`);
      },
    }),
    mutationCache: new MutationCache({
      onError: (error, _variables, _context, mutation) => {
        report('mutation', error);
        if (mutation.meta?.errorToast) reportError(error);
      },
    }),
  });
}
