// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { describe, expect, it } from 'vitest';
import { classifyError, isDataReadRefusal } from './errors';

const refusal = (status: number, message: string, code = 'UNAUTHORIZED') =>
  new ApiError(status, { code, message });

describe('isDataReadRefusal', () => {
  it('recognizes the platform’s refusal, answered 403 or 400', () => {
    expect(isDataReadRefusal(refusal(403, 'You need: /catalog/read on tenant t1'))).toBe(true);
    expect(isDataReadRefusal(refusal(400, 'You are not authorized to realize this operation.'))).toBe(true);
    expect(classifyError(refusal(400, 'no'))).toBe('forbidden');
  });

  it('recognizes the refusal of one table to a caller who reads others', () => {
    const error = refusal(403, 'Table forbidden', 'DATAWAREHOUSE_TABLE_FORBIDDEN');
    expect(isDataReadRefusal(error)).toBe(true);
    expect(classifyError(error)).toBe('forbidden');
  });

  it('leaves alone a broken query, an expired session and a refusal of the warehouse itself', () => {
    expect(isDataReadRefusal(refusal(400, 'line 1:8', 'DATAWAREHOUSE_QUERY_INVALID'))).toBe(false);
    expect(isDataReadRefusal(refusal(401, 'no'))).toBe(false);
    expect(isDataReadRefusal(refusal(403, 'You need: /datawarehouse/read on datawarehouse d1'))).toBe(false);
    expect(isDataReadRefusal(new Error('network'))).toBe(false);
  });
});
