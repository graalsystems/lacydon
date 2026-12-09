// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { beforeAll, describe, expect, it, vi } from 'vitest';
import i18n from '@/i18n';
import { createQueryClient, queryClientOptions } from './query-client';

const toastError = vi.hoisted(() => vi.fn());
vi.mock('sonner', () => ({ toast: { error: toastError, success: vi.fn() } }));

const { retry, retryDelay } = queryClientOptions.queries;

describe('queryClientOptions — nouveaux essais', () => {
  it('une écriture n’est jamais retentée d’office', () => {
    expect(queryClientOptions.mutations.retry).toBe(false);
  });

  it('une lecture en 503 est retentée une fois, après le Retry-After (plafonné à 10 s)', () => {
    const busy = new ApiError(503, { code: 'DATABASE_BUSY' }, undefined, 5);
    expect(retry(0, busy)).toBe(true);
    expect(retry(1, busy)).toBe(false);
    expect(retryDelay(0, busy)).toBe(5000);
    expect(retryDelay(0, new ApiError(503, {}, undefined, 120))).toBe(10_000);
  });

  it('refus, absence et fonction coupée ne sont pas retentés', () => {
    for (const status of [401, 403, 404, 501]) expect(retry(0, new ApiError(status, {}))).toBe(false);
  });
});

describe('createQueryClient — onError global', () => {
  beforeAll(() => i18n.changeLanguage('fr'));
  const TRACE = '4bf92f3577b34da6a3ce929d0e0e4736';
  const failing = (error: unknown) => () => Promise.reject(error);

  it('sans meta.errorToast, ni requête ni mutation ne lève de toast : l’écran signale déjà l’échec', async () => {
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

  it('meta.errorToast : toast traduit, avec la référence d’une erreur serveur', async () => {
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

  it('meta.errorToast ne transforme jamais un 501 feature_disabled en toast', async () => {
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

describe('createQueryClient — rapport à graal-api', () => {
  it('chaque échec de requête et de mutation est confié au rapporteur, avec sa sorte', async () => {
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
