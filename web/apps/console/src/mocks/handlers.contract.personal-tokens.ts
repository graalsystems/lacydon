// SPDX-License-Identifier: Apache-2.0
import { disablePersonalTokensMock } from './personal-tokens-handlers';
import type { ScimCase } from './handlers.contract.scim';

/** Contract cases of the personal tokens (ADR 0138), added to `CASES` by `handlers.contract.test.ts`. */
export function personalTokenCases(): ScimCase[] {
  const setup = disablePersonalTokensMock;
  return [
    { name: 'personal tokens: off (501)', method: 'GET', path: '/me/tokens', setup, status: 501 },
    { name: 'personal tokens: mine', method: 'GET', path: '/me/tokens', status: 200 },
    {
      name: 'personal tokens: create',
      method: 'POST',
      path: '/me/tokens',
      body: { name: 'nightly', scopes: ['lake:query'], days: 30 },
      contentType: 'application/json',
      status: 201,
    },
    { name: 'personal tokens: revoke mine', method: 'DELETE', path: '/me/tokens/pt_1', status: 204 },
    { name: 'personal tokens: of a user', method: 'GET', path: '/users/usr_1/tokens', status: 200 },
    {
      name: 'personal tokens: revoke one of a user',
      method: 'DELETE',
      path: '/users/usr_1/tokens/pt_1',
      status: 204,
    },
  ];
}
