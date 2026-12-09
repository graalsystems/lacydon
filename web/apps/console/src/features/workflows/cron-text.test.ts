// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import i18n from '@/i18n';
import { describeCron } from './cron-text';

const fr = i18n.getFixedT('fr');
const en = i18n.getFixedT('en');

describe('describeCron', () => {
  it.each([
    ['17 2 * * *', 'Tous les jours à 02:17'],
    ['0 6 * * 1-5', 'Du lundi au vendredi à 06:00'],
    ['30 7 * * 1,3', 'Lundi et mercredi à 07:30'],
    ['0 5 * * MON', 'Lundi à 05:00'],
    ['0 3 1 * *', 'Le 1 de chaque mois à 03:00'],
    ['*/15 * * * *', 'Toutes les 15 minutes'],
    ['5 * * * *', 'Toutes les heures, à la minute 5'],
    ['0 */2 * * *', 'Toutes les 2 heures, à la minute 0'],
    ['0 0 6 * * ?', 'Tous les jours à 06:00'],
  ])('%s → %s', (cron, text) => {
    expect(describeCron(fr, cron, 'fr')).toBe(text);
  });

  it('parle anglais avec les noms de jour de la langue', () => {
    expect(describeCron(en, '0 6 * * 1-5', 'en')).toBe('Monday to Friday at 06:00');
  });

  it('rend null pour une forme non lue, plutôt qu’une phrase approximative', () => {
    for (const cron of ['0 6 * 1 *', '0 6 1 * 1', '0 6-8 * * *', '30 0 6 * * *', 'n’importe quoi', undefined])
      expect(describeCron(fr, cron, 'fr')).toBeNull();
  });
});
