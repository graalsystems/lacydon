// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { validateCron } from './cron';

describe('validateCron', () => {
  it('accepte les formes courantes à 5 et 6 champs', () => {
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

  it('refuse un nombre de champs incorrect', () => {
    expect(validateCron('0 6 * *')).toEqual({ field: '*', reason: 'count' });
    expect(validateCron('0 0 0 6 * * *')).toEqual({ field: '*', reason: 'count' });
  });

  it('refuse une valeur hors bornes, en nommant le champ', () => {
    expect(validateCron('99 * * * *')).toEqual({ field: 'minute', reason: 'range' });
    expect(validateCron('0 25 * * *')).toEqual({ field: 'hour', reason: 'range' });
    expect(validateCron('0 6 32 * *')).toEqual({ field: 'dayOfMonth', reason: 'range' });
    expect(validateCron('0 6 * XYZ *')).toEqual({ field: 'month', reason: 'range' });
    expect(validateCron('0 6 * * 9')).toEqual({ field: 'dayOfWeek', reason: 'range' });
  });

  it('refuse une plage inversée et un pas nul', () => {
    expect(validateCron('0 18-8 * * *')).toEqual({ field: 'hour', reason: 'range' });
    expect(validateCron('*/0 * * * *')).toEqual({ field: 'minute', reason: 'syntax' });
  });

  it('refuse une syntaxe illisible', () => {
    expect(validateCron('0 6 * * **')).toEqual({ field: 'dayOfWeek', reason: 'syntax' });
    // 6 champs : `a` tombe sur le mois, qui accepte des noms — donc « hors bornes », pas « syntaxe ».
    expect(validateCron('0 6 * * a b')).toEqual({ field: 'month', reason: 'range' });
    expect(validateCron('0-,- * * * *')).toEqual({ field: 'minute', reason: 'syntax' });
  });
});
