// SPDX-License-Identifier: Apache-2.0
/**
 * Validation d'une expression cron, à 5 champs (`min h jour mois jour-semaine`) ou 6 (avec les
 * secondes en tête, forme Quartz/Spring utilisée par `CronSchedule` du contrat).
 *
 * Pourquoi ce fichier existe : le legacy déclarait `cron_expression: ['']`, un champ texte libre
 * sans aucun validateur (`vague-1/workflows-liste-et-nouveau.md`, « pièges du legacy »). Un cron
 * invalide partait donc en production sans un mot. Ici, il ne passe pas le formulaire.
 *
 * Non couvert volontairement : `L`, `W`, `#`, `LW` (Quartz) — le périmètre v1 n'en a pas besoin et
 * les accepter sans les interpréter donnerait une fausse impression de validation.
 */
export type CronProblem = { field: string; reason: 'range' | 'syntax' } | { field: '*'; reason: 'count' };

type FieldRule = { name: string; min: number; max: number; names?: readonly string[]; wildcards?: string };

const MONTHS = ['jan', 'feb', 'mar', 'apr', 'may', 'jun', 'jul', 'aug', 'sep', 'oct', 'nov', 'dec'] as const;
const DAYS = ['sun', 'mon', 'tue', 'wed', 'thu', 'fri', 'sat'] as const;

const SECOND: FieldRule = { name: 'second', min: 0, max: 59 };
const MINUTE: FieldRule = { name: 'minute', min: 0, max: 59 };
const HOUR: FieldRule = { name: 'hour', min: 0, max: 23 };
const DAY_OF_MONTH: FieldRule = { name: 'dayOfMonth', min: 1, max: 31, wildcards: '?' };
const MONTH: FieldRule = { name: 'month', min: 1, max: 12, names: MONTHS };
const DAY_OF_WEEK: FieldRule = { name: 'dayOfWeek', min: 0, max: 7, names: DAYS, wildcards: '?' };

const FIVE = [MINUTE, HOUR, DAY_OF_MONTH, MONTH, DAY_OF_WEEK];
const SIX = [SECOND, ...FIVE];

/** `null` = expression valide. Sinon, de quoi construire un message traduit. */
export function validateCron(expression: string): CronProblem | null {
  const parts = expression.trim().split(/\s+/u).filter(Boolean);
  if (parts.length !== 5 && parts.length !== 6) return { field: '*', reason: 'count' };
  const rules = parts.length === 6 ? SIX : FIVE;
  for (const [index, rule] of rules.entries()) {
    const problem = validateField(parts[index] ?? '', rule);
    if (problem) return { field: rule.name, reason: problem };
  }
  return null;
}

function validateField(raw: string, rule: FieldRule): 'range' | 'syntax' | null {
  if (rule.wildcards?.includes(raw)) return null;
  for (const item of raw.split(',')) {
    const problem = validateItem(item, rule);
    if (problem) return problem;
  }
  return null;
}

function validateItem(item: string, rule: FieldRule): 'range' | 'syntax' | null {
  const [range, step, ...rest] = item.split('/');
  if (rest.length > 0 || range === undefined || range === '') return 'syntax';
  if (step !== undefined && (!/^\d+$/u.test(step) || Number(step) === 0)) return 'syntax';
  if (range === '*') return null;

  const [from, to, ...extra] = range.split('-');
  if (extra.length > 0 || from === undefined) return 'syntax';
  const start = toNumber(from, rule);
  if (typeof start === 'string') return start;
  if (to === undefined) return null;
  const end = toNumber(to, rule);
  if (typeof end === 'string') return end;
  return end < start ? 'range' : null;
}

/** Un nombre, ou la raison pour laquelle ce n'en est pas un : hors bornes (`range`) ou illisible. */
function toNumber(token: string, rule: FieldRule): number | 'range' | 'syntax' {
  if (/^\d+$/u.test(token)) {
    const value = Number(token);
    return value >= rule.min && value <= rule.max ? value : 'range';
  }
  if (!rule.names || !/^[A-Za-z]+$/u.test(token)) return 'syntax';
  const index = rule.names.indexOf(token.toLowerCase() as never);
  return index === -1 ? 'range' : index + rule.min;
}
