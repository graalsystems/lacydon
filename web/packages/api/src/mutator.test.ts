// SPDX-License-Identifier: Apache-2.0
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApiError } from './http-error';
import { apiFetch, setApiBaseUrl } from './mutator';
import { setAccessToken, setCurrentTenant } from './tenant';

type Call = { url: string; init: RequestInit };

function stubFetch(response: Response): Call[] {
  const calls: Call[] = [];
  vi.stubGlobal('fetch', (url: string, init: RequestInit) => {
    calls.push({ url, init });
    return Promise.resolve(response.clone());
  });
  return calls;
}

const json = (body: unknown, status = 200) =>
  new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/vnd.graal.systems.v1.job+json' },
  });

afterEach(() => {
  vi.unstubAllGlobals();
  setCurrentTenant('');
  setAccessToken(null);
  setApiBaseUrl('/api/v1');
});

describe('apiFetch', () => {
  it('injecte X-Tenant et Authorization sans que l’appelant les passe', async () => {
    const calls = stubFetch(json({ id: 'job_1' }));
    setCurrentTenant('energie-demo');
    setAccessToken('jeton-de-test');
    await apiFetch({ url: '/jobs', method: 'get' });
    const headers = new Headers(calls[0]?.init.headers);
    expect(headers.get('X-Tenant')).toBe('energie-demo');
    expect(headers.get('Authorization')).toBe('Bearer jeton-de-test');
  });

  it('un 503 DATABASE_BUSY porte son Retry-After dans l’ApiError', async () => {
    stubFetch(
      new Response(JSON.stringify({ code: 'DATABASE_BUSY', message: 'database busy' }), {
        status: 503,
        headers: { 'Content-Type': 'application/json', 'Retry-After': '5' },
      }),
    );
    const error = await apiFetch({ url: '/jobs', method: 'post', data: {} }).catch((e: unknown) => e);
    expect(error).toBeInstanceOf(ApiError);
    expect((error as ApiError).isBusy).toBe(true);
    expect((error as ApiError).retryAfterSeconds).toBe(5);
    expect((error as ApiError).code).toBe('DATABASE_BUSY');
  });

  it('un 500 porte la référence de corrélation : traceId du corps, sinon X-Request-Id', async () => {
    stubFetch(
      new Response(JSON.stringify({ code: 'INTERNAL_ERROR', message: 'boom' }), {
        status: 500,
        headers: { 'Content-Type': 'application/json', 'X-Request-Id': '4bf92f3577b34da6a3ce929d0e0e4736' },
      }),
    );
    const fromHeader = await apiFetch({ url: '/jobs', method: 'get' }).catch((e: unknown) => e);
    expect((fromHeader as ApiError).traceId).toBe('4bf92f3577b34da6a3ce929d0e0e4736');

    stubFetch(
      new Response(JSON.stringify({ code: 'INTERNAL_ERROR', traceId: 'abcdef0123456789' }), {
        status: 500,
        headers: { 'Content-Type': 'application/json', 'X-Request-Id': 'autre' },
      }),
    );
    const fromBody = await apiFetch({ url: '/jobs', method: 'get' }).catch((e: unknown) => e);
    expect((fromBody as ApiError).traceId).toBe('abcdef0123456789');

    stubFetch(json({ code: 'INTERNAL_ERROR' }, 500));
    const without = await apiFetch({ url: '/jobs', method: 'get' }).catch((e: unknown) => e);
    expect((without as ApiError).traceId).toBeUndefined();
  });

  it('préserve la query string embarquée dans le chemin (/code?download)', async () => {
    const calls = stubFetch(json({}));
    await apiFetch({ url: '/code?download', method: 'get', params: { id: 'c1' } });
    expect(calls[0]?.url).toBe('/api/v1/code?download=&id=c1');
  });

  it('demande `application/*+json` par défaut : `application/json` rend 404 sur graal-api', async () => {
    const calls = stubFetch(json([]));
    await apiFetch({ url: '/projects', method: 'get' });
    expect(new Headers(calls[0]?.init.headers).get('Accept')).toBe('application/*+json');
  });

  it('pose le media type vnd de la ressource en Content-Type ET Accept sur une écriture', async () => {
    const calls = stubFetch(json({ id: 'p1' }));
    await apiFetch({ url: '/projects', method: 'post', data: { name: 'x' }, resource: 'project' });
    const headers = new Headers(calls[0]?.init.headers);
    expect(headers.get('Content-Type')).toBe('application/vnd.graal.systems.v1.project+json');
    expect(headers.get('Accept')).toBe('application/vnd.graal.systems.v1.project+json');
  });

  it('envoie un FormData tel quel, sans Content-Type JSON', async () => {
    const calls = stubFetch(
      new Response('zip', { status: 200, headers: { 'Content-Type': 'application/zip' } }),
    );
    const form = new FormData();
    form.append('file', new Blob(['{}'], { type: 'application/json' }), 'dag.json');
    const blob = await apiFetch<Blob>({
      url: '/code?download',
      method: 'post',
      body: form,
      responseType: 'blob',
    });
    expect(blob).toBeInstanceOf(Blob);
    const headers = new Headers(calls[0]?.init.headers);
    expect(headers.get('Content-Type')).toBeNull();
    expect(headers.get('Accept')).toBe('*/*');
    expect(calls[0]?.init.body).toBe(form);
  });

  it('utilise le media type JSON Patch pour un PATCH', async () => {
    const calls = stubFetch(json({}));
    await apiFetch({
      url: '/jobs/job_1',
      method: 'patch',
      data: [{ op: 'replace', path: '/name', value: 'b' }],
    });
    expect(new Headers(calls[0]?.init.headers).get('Content-Type')).toBe('application/json-patch+json');
  });

  it('lève une ApiError et reconnaît 501 feature_disabled', async () => {
    stubFetch(json({ code: 'feature_disabled' }, 501));
    const error = await apiFetch({ url: '/ml/models', method: 'get' }).catch((e: unknown) => e);
    expect(error).toBeInstanceOf(ApiError);
    expect((error as ApiError).isFeatureDisabled).toBe(true);
  });
});
