// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';

/**
 * Une expression cron en clair (« Tous les jours à 02:17 », « Du lundi au vendredi à 06:00 »), pour les
 * formes courantes seulement. Toute autre forme rend `null` : l'écran montre alors l'expression telle
 * quelle plutôt qu'une phrase approximative. Les secondes (forme à 6 champs) doivent valoir 0.
 */
export function describeCron(t: TFunction, expression: string | undefined, locale: string): string | null {
  const parts = (expression ?? '').trim().split(/\s+/u).filter(Boolean);
  if (parts.length === 6) {
    if (parts[0] !== '0') return null;
    parts.shift();
  }
  if (parts.length !== 5) return null;
  const [minute, hour, dayOfMonth, month, dayOfWeek] = parts as [string, string, string, string, string];
  const anyDay = (value: string) => value === '*' || value === '?';
  if (month !== '*') return null;

  if (hour === '*' && anyDay(dayOfMonth) && anyDay(dayOfWeek)) {
    if (minute === '*') return t('workflowEditor.summary.cron.everyMinute');
    const every = /^\*\/(\d+)$/u.exec(minute);
    if (every) return t('workflowEditor.summary.cron.everyMinutes', { count: Number(every[1]) });
    if (isNumber(minute, 59)) return t('workflowEditor.summary.cron.hourly', { minute: Number(minute) });
    return null;
  }
  const everyHours = /^\*\/(\d+)$/u.exec(hour);
  if (everyHours && isNumber(minute, 59) && anyDay(dayOfMonth) && anyDay(dayOfWeek))
    return t('workflowEditor.summary.cron.everyHours', {
      count: Number(everyHours[1]),
      minute: Number(minute),
    });

  if (!isNumber(minute, 59) || !isNumber(hour, 23)) return null;
  const time = `${hour.padStart(2, '0')}:${minute.padStart(2, '0')}`;
  if (anyDay(dayOfMonth) && anyDay(dayOfWeek)) return t('workflowEditor.summary.cron.daily', { time });
  if (anyDay(dayOfMonth)) {
    const days = weekdays(t, dayOfWeek, locale);
    return days ? capitalize(t('workflowEditor.summary.cron.weekly', { days, time }), locale) : null;
  }
  if (anyDay(dayOfWeek) && isNumber(dayOfMonth, 31) && Number(dayOfMonth) >= 1)
    return t('workflowEditor.summary.cron.monthly', { day: Number(dayOfMonth), time });
  return null;
}

const isNumber = (value: string, max: number) => /^\d{1,2}$/u.test(value) && Number(value) <= max;

const DAY_NAMES = ['sun', 'mon', 'tue', 'wed', 'thu', 'fri', 'sat'];

/** `1-5` → « du lundi au vendredi », `1,3` → « lundi, mercredi » ; `null` pour une forme non lue. */
function weekdays(t: TFunction, field: string, locale: string): string | null {
  const range = /^(\w+)-(\w+)$/u.exec(field);
  if (range) {
    const from = dayIndex(range[1]!);
    const to = dayIndex(range[2]!);
    if (from === null || to === null) return null;
    return t('workflowEditor.summary.cron.dayRange', {
      from: dayName(from, locale),
      to: dayName(to, locale),
    });
  }
  const days = field.split(',').map(dayIndex);
  if (days.some((day) => day === null)) return null;
  return new Intl.ListFormat(locale, { type: 'conjunction' }).format(
    days.map((day) => dayName(day!, locale)),
  );
}

function dayIndex(value: string): number | null {
  if (/^\d$/u.test(value) && Number(value) <= 7) return Number(value) % 7;
  const index = DAY_NAMES.indexOf(value.toLowerCase());
  return index >= 0 ? index : null;
}

/** Le nom du jour dans la langue de l'écran : le 2023-01-01 était un dimanche. */
const dayName = (index: number, locale: string) =>
  new Intl.DateTimeFormat(locale, { weekday: 'long', timeZone: 'UTC' }).format(
    new Date(Date.UTC(2023, 0, 1 + index)),
  );

const capitalize = (text: string, locale: string) => text.charAt(0).toLocaleUpperCase(locale) + text.slice(1);
