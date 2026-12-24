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
  it('injects X-Tenant and Authorization without the caller passing them', async () => {
    const calls = stubFetch(json({ id: 'job_1' }));
    setCurrentTenant('energie-demo');
    setAccessToken('test-token');
    await apiFetch({ url: '/jobs', method: 'get' });
    const headers = new Headers(calls[0]?.init.headers);
    expect(headers.get('X-Tenant')).toBe('energie-demo');
    expect(headers.get('Authorization')).toBe('Bearer test-token');
  });

  it('a 503 DATABASE_BUSY carries its Retry-After in the ApiError', async () => {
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

  it('a 500 carries the correlation reference: traceId from the body, otherwise X-Request-Id', async () => {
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
        headers: { 'Content-Type': 'application/json', 'X-Request-Id': 'other' },
      }),
    );
    const fromBody = await apiFetch({ url: '/jobs', method: 'get' }).catch((e: unknown) => e);
    expect((fromBody as ApiError).traceId).toBe('abcdef0123456789');

    stubFetch(json({ code: 'INTERNAL_ERROR' }, 500));
    const without = await apiFetch({ url: '/jobs', method: 'get' }).catch((e: unknown) => e);
    expect((without as ApiError).traceId).toBeUndefined();
  });

  it('preserves the query string embedded in the path (/code?download)', async () => {
    const calls = stubFetch(json({}));
    await apiFetch({ url: '/code?download', method: 'get', params: { id: 'c1' } });
    expect(calls[0]?.url).toBe('/api/v1/code?download=&id=c1');
  });

  it('asks for `application/*+json` by default: `application/json` returns 404 on graal-api', async () => {
    const calls = stubFetch(json([]));
    await apiFetch({ url: '/projects', method: 'get' });
    expect(new Headers(calls[0]?.init.headers).get('Accept')).toBe('application/*+json');
  });

  it('sets the vnd media type of the resource as Content-Type AND Accept on a write', async () => {
    const calls = stubFetch(json({ id: 'p1' }));
    await apiFetch({ url: '/projects', method: 'post', data: { name: 'x' }, resource: 'project' });
    const headers = new Headers(calls[0]?.init.headers);
    expect(headers.get('Content-Type')).toBe('application/vnd.graal.systems.v1.project+json');
    expect(headers.get('Accept')).toBe('application/vnd.graal.systems.v1.project+json');
  });

  it('sends a FormData as is, without a JSON Content-Type', async () => {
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

  it('uses the JSON Patch media type for a PATCH', async () => {
    const calls = stubFetch(json({}));
    await apiFetch({
      url: '/jobs/job_1',
      method: 'patch',
      data: [{ op: 'replace', path: '/name', value: 'b' }],
    });
    expect(new Headers(calls[0]?.init.headers).get('Content-Type')).toBe('application/json-patch+json');
  });

  it('raises an ApiError and recognizes 501 feature_disabled', async () => {
    stubFetch(json({ code: 'feature_disabled' }, 501));
    const error = await apiFetch({ url: '/ml/models', method: 'get' }).catch((e: unknown) => e);
    expect(error).toBeInstanceOf(ApiError);
    expect((error as ApiError).isFeatureDisabled).toBe(true);
  });
});
