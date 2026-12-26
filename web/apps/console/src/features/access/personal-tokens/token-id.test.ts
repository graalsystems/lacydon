// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { personalTokenClient, tokenIdStart } from './token-id';

describe('the client of a call made with a personal token', () => {
  it('reads the token id, on new lines and not on old ones', () => {
    expect(personalTokenClient('personal-token:tokenid_of_a_test')).toEqual({ id: 'tokenid_of_a_test' });
    expect(personalTokenClient('personal-token')).toEqual({});
    expect(personalTokenClient('graal-ui')).toBeUndefined();
    expect(personalTokenClient(undefined)).toBeUndefined();
    expect(tokenIdStart('tokenid_of_a_test')).toBe('tokenid_');
  });
});
