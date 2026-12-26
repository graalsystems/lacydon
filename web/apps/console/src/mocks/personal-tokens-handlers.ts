// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { runtimeEnv } from '@/lib/env';

/**
 * Personal tokens (ADR 0138): `/me/tokens` and `/users/{id}/tokens`. An installation has them off by default; the
 * mocks have them on, like the rest, and answer 501 `feature_disabled` with
 * `sessionStorage['graal.mock.personal-tokens'] = 'off'`.
 */
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;
const off = () =>
  HttpResponse.json(
    { code: 'feature_disabled', message: 'personal-tokens is disabled' },
    { status: 501, headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' } },
  );

type Token = {
  id: string;
  name: string;
  scopes: string[];
  last_four: string;
  created: string;
  expires: string;
  revoked?: string;
};

/** The clock of the page: a token just created is not already past its end. */
const now = () => new Date();
let tokens: Token[] = [];
let disabled = false;

export function resetPersonalTokensDb(): void {
  tokens = [];
  disabled = false;
}

export function disablePersonalTokensMock(): void {
  disabled = true;
}

const on = () =>
  !disabled &&
  (typeof sessionStorage === 'undefined' || sessionStorage.getItem('graal.mock.personal-tokens') !== 'off');

const revoke = (id: string) => {
  tokens = tokens.map((token) => (token.id === id ? { ...token, revoked: now().toISOString() } : token));
  return new HttpResponse(null, { status: 204 });
};

export function personalTokenHandlers() {
  return [
    http.get(route('/me/tokens'), () => (on() ? HttpResponse.json(tokens) : off())),
    http.post(route('/me/tokens'), async ({ request }) => {
      if (!on()) return off();
      const body = (await request.json()) as { name: string; scopes: string[]; days?: number };
      if ((body.days ?? 30) > 90)
        return HttpResponse.json(
          { code: 'PERSONAL_TOKEN_INVALID', message: 'Personal token invalid: days: 1 to 90' },
          { status: 400 },
        );
      const token: Token = {
        id: `pt_${tokens.length + 1}`,
        name: body.name,
        scopes: body.scopes,
        last_four: 'xxxx',
        created: now().toISOString(),
        expires: new Date(now().getTime() + (body.days ?? 30) * 86_400_000).toISOString(),
      };
      tokens = [token, ...tokens];
      return HttpResponse.json({ ...token, token: 'gp1.mock.token.xxxxxxxx' }, { status: 201 });
    }),
    http.delete(route('/me/tokens/:tokenId'), ({ params }) =>
      on() ? revoke(String(params['tokenId'])) : off(),
    ),
    http.get(route('/users/:userId/tokens'), () =>
      on()
        ? HttpResponse.json(tokens.map(({ scopes: _scopes, last_four: _last, ...token }) => token))
        : off(),
    ),
    http.delete(route('/users/:userId/tokens/:tokenId'), ({ params }) =>
      on() ? revoke(String(params['tokenId'])) : off(),
    ),
  ];
}
