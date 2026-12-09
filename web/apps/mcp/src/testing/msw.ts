// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse, type HttpHandler } from 'msw';
import { handleApi, handleToken, type FakeRequest } from './fake-api.ts';

/**
 * Handlers MSW du faux `graal-api`, dans la lignée de ceux de la console
 * (`web/apps/console/src/mocks/handlers.ts`) : mêmes chemins, mêmes media types, même état.
 * Ils délèguent à `handleApi`, donc les tests et le serveur HTTP de `serve-fake-api.ts` exercent
 * exactement le même faux.
 */
export const FAKE_API_URL = 'http://graal-api.test';
export const FAKE_KEYCLOAK_URL = 'http://keycloak.test';

function headersOf(request: Request): Record<string, string> {
  const headers: Record<string, string> = {};
  request.headers.forEach((value, key) => {
    headers[key.toLowerCase()] = value;
  });
  return headers;
}

async function bodyOf(request: Request): Promise<unknown> {
  const contentType = request.headers.get('Content-Type') ?? '';
  if (contentType.startsWith('multipart/form-data')) {
    const form = await request.formData();
    const parts: Array<{ filename: string; size: number; bytes: Uint8Array }> = [];
    for (const [, value] of form.entries()) {
      if (typeof value === 'string') continue;
      parts.push({
        filename: value.name,
        size: value.size,
        bytes: new Uint8Array(await value.arrayBuffer()),
      });
    }
    return parts;
  }
  const text = await request.text();
  if (!text) return undefined;
  try {
    return JSON.parse(text) as unknown;
  } catch {
    return text;
  }
}

function toResponse(result: ReturnType<typeof handleApi>): Response {
  if (result.body instanceof Uint8Array) {
    return new HttpResponse(result.body.slice().buffer, { status: result.status, headers: result.headers });
  }
  if (result.body === undefined)
    return new HttpResponse(null, { status: result.status, headers: result.headers });
  return HttpResponse.json(result.body as Parameters<typeof HttpResponse.json>[0], {
    status: result.status,
    headers: result.headers,
  });
}

export function fakeHandlers(): HttpHandler[] {
  const api = async ({ request }: { request: Request }) => {
    const url = new URL(request.url);
    const call: FakeRequest = {
      method: request.method,
      path: url.pathname,
      query: url.searchParams,
      headers: headersOf(request),
      body: await bodyOf(request),
    };
    return toResponse(handleApi(call));
  };

  return [
    http.post(
      `${FAKE_KEYCLOAK_URL}/realms/:realm/protocol/openid-connect/token`,
      async ({ request, params }) => {
        const body = new URLSearchParams(await request.text());
        const result = handleToken(FAKE_KEYCLOAK_URL, String(params['realm']), body);
        return HttpResponse.json(result.body as Parameters<typeof HttpResponse.json>[0], {
          status: result.status,
          headers: result.headers,
        });
      },
    ),
    http.get(`${FAKE_API_URL}/*`, api),
    http.post(`${FAKE_API_URL}/*`, api),
    http.put(`${FAKE_API_URL}/*`, api),
    http.patch(`${FAKE_API_URL}/*`, api),
    http.delete(`${FAKE_API_URL}/*`, api),
  ];
}
