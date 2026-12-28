// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { returnAddress } from './return-to';

describe('returnAddress', () => {
  it('keeps an address of the console as it is: path, query and hash', () => {
    for (const address of [
      '/',
      '/acme/jobs',
      '/acme/glossary?search=%222024%22#terms',
      '/acme/sessions/new?code=select+1&page=2',
      '/acme/catalog/raw/db/$audit',
      '/acme/login',
      // Longer than a notification link may be: filters and code add up.
      `/acme/sessions/new?code=${'a'.repeat(2000)}`,
    ]) {
      expect(returnAddress(address), address).toBe(address);
    }
  });

  it('refuses what could leave the console', () => {
    for (const address of [
      '//host/x',
      '/\\host/x',
      '/x\\y',
      '/\t/host',
      ' //host',
      'https://host/x',
      'javascript:alert(1)',
      'acme/jobs',
      '',
      '/a/../login',
      '/%2e%2E/x',
      undefined,
      42,
    ]) {
      expect(returnAddress(address), String(address)).toBeUndefined();
    }
  });

  it('refuses the steps of the sign-in, however they are written', () => {
    for (const address of [
      '/login',
      '/login?returnTo=%2Facme',
      '/callback?code=x&state=y',
      '/silent-callback',
      '/Callback/',
      '/%6Cogin#x',
    ]) {
      expect(returnAddress(address), address).toBeUndefined();
    }
  });
});
