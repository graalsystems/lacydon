// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { validateCron } from './cron';

describe('validateCron', () => {
  it('accepts the common 5- and 6-field forms', () => {
    for (const expression of [
      '0 6 * * *',
      '*/15 * * * *',
      '0 5 * * 1',
      '0 0 1 JAN *',
      '0 8-18/2 * * MON-FRI',
      '30 0 6 * * *',
    ]) {
      expect(validateCron(expression), expression).toBeNull();
    }
  });

  it('refuses an incorrect number of fields', () => {
    expect(validateCron('0 6 * *')).toEqual({ field: '*', reason: 'count' });
    expect(validateCron('0 0 0 6 * * *')).toEqual({ field: '*', reason: 'count' });
  });

  it('refuses an out-of-range value, naming the field', () => {
    expect(validateCron('99 * * * *')).toEqual({ field: 'minute', reason: 'range' });
    expect(validateCron('0 25 * * *')).toEqual({ field: 'hour', reason: 'range' });
    expect(validateCron('0 6 32 * *')).toEqual({ field: 'dayOfMonth', reason: 'range' });
    expect(validateCron('0 6 * XYZ *')).toEqual({ field: 'month', reason: 'range' });
    expect(validateCron('0 6 * * 9')).toEqual({ field: 'dayOfWeek', reason: 'range' });
  });

  it('refuses a reversed range and a zero step', () => {
    expect(validateCron('0 18-8 * * *')).toEqual({ field: 'hour', reason: 'range' });
    expect(validateCron('*/0 * * * *')).toEqual({ field: 'minute', reason: 'syntax' });
  });

  it('refuses unreadable syntax', () => {
    expect(validateCron('0 6 * * **')).toEqual({ field: 'dayOfWeek', reason: 'syntax' });
    // 6 fields: `a` falls on the month, which accepts names — so "out of bounds", not "syntax".
    expect(validateCron('0 6 * * a b')).toEqual({ field: 'month', reason: 'range' });
    expect(validateCron('0-,- * * * *')).toEqual({ field: 'minute', reason: 'syntax' });
  });
});
