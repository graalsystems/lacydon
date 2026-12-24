// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { beforeAll, describe, expect, it, vi } from 'vitest';
import i18n from '@/i18n';
import { createQueryClient, queryClientOptions } from './query-client';

const toastError = vi.hoisted(() => vi.fn());
vi.mock('sonner', () => ({ toast: { error: toastError, success: vi.fn() } }));

const { retry, retryDelay } = queryClientOptions.queries;

describe('queryClientOptions: retries', () => {
  it('a write is never retried automatically', () => {
    expect(queryClientOptions.mutations.retry).toBe(false);
  });

  it('a read that gets a 503 is retried once, after the Retry-After (capped at 10 s)', () => {
    const busy = new ApiError(503, { code: 'DATABASE_BUSY' }, undefined, 5);
    expect(retry(0, busy)).toBe(true);
    expect(retry(1, busy)).toBe(false);
    expect(retryDelay(0, busy)).toBe(5000);
    expect(retryDelay(0, new ApiError(503, {}, undefined, 120))).toBe(10_000);
  });

  it('refusal, missing resource and disabled feature are not retried', () => {
    for (const status of [401, 403, 404, 501]) expect(retry(0, new ApiError(status, {}))).toBe(false);
  });
});

describe('createQueryClient — onError global', () => {
  beforeAll(() => i18n.changeLanguage('fr'));
  const TRACE = '4bf92f3577b34da6a3ce929d0e0e4736';
  const failing = (error: unknown) => () => Promise.reject(error);

  it('without meta.errorToast, neither query nor mutation raises a toast: the screen already reports the failure', async () => {
    toastError.mockClear();
    const client = createQueryClient();
    const boom = new ApiError(500, { traceId: TRACE });
    await client.fetchQuery({ queryKey: ['a'], queryFn: failing(boom), retry: false }).catch(() => undefined);
    await client
      .getMutationCache()
      .build(client, { mutationFn: failing(boom) })
      .execute(undefined)
      .catch(() => undefined);
    expect(toastError).not.toHaveBeenCalled();
  });

  it('meta.errorToast: translated toast, with the reference of a server error', async () => {
    toastError.mockClear();
    const client = createQueryClient();
    await client
      .fetchQuery({
        queryKey: ['b'],
        queryFn: failing(new ApiError(500, { traceId: TRACE })),
        retry: false,
        meta: { errorToast: true },
      })
      .catch(() => undefined);
    expect(toastError).toHaveBeenCalledWith(
      'La demande n’a pas abouti. Réessayez dans un instant.',
      expect.objectContaining({ description: 'Référence : 4bf92f35', id: expect.stringMatching(/^query:/u) }),
    );

    toastError.mockClear();
    await client
      .getMutationCache()
      .build(client, { mutationFn: failing(new ApiError(500, {})), meta: { errorToast: true } })
      .execute(undefined)
      .catch(() => undefined);
    expect(toastError).toHaveBeenCalledOnce();
    expect(toastError.mock.calls[0]?.[1]).not.toHaveProperty('description');
  });

  it('meta.errorToast never turns a 501 feature_disabled into a toast', async () => {
    toastError.mockClear();
    const client = createQueryClient();
    await client
      .fetchQuery({
        queryKey: ['c'],
        queryFn: failing(new ApiError(501, { code: 'feature_disabled' })),
        retry: false,
        meta: { errorToast: true },
      })
      .catch(() => undefined);
    expect(toastError).not.toHaveBeenCalled();
  });
});

describe('createQueryClient — reporting to graal-api', () => {
  it('every query and mutation failure is handed to the reporter, with its kind', async () => {
    const report = vi.fn();
    const client = createQueryClient(report);
    const boom = new ApiError(500, {});
    await client
      .fetchQuery({ queryKey: ['r'], queryFn: () => Promise.reject(boom), retry: false })
      .catch(() => undefined);
    await client
      .getMutationCache()
      .build(client, { mutationFn: () => Promise.reject(boom) })
      .execute(undefined)
      .catch(() => undefined);
    expect(report.mock.calls).toEqual([
      ['query', boom],
      ['mutation', boom],
    ]);
  });
});
