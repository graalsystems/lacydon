// SPDX-License-Identifier: Apache-2.0
import type { personalTokensFr } from './personal-tokens.fr';

type DeepStrings<T> = { [K in keyof T]: T[K] extends string ? string : DeepStrings<T[K]> };

/** English texts of the personal tokens (ADR 0138). Same keys as `personal-tokens.fr.ts`. */
export const personalTokensEn: DeepStrings<typeof personalTokensFr> = {
  title: 'My tokens',
  description:
    'A personal token is a password for the SQL connection only. It opens neither the console nor the API.',
  name: 'Name',
  days: 'Lifetime (days)',
  create: 'Create token',
  scopeHint: 'Scope: lake:query (query the warehouses). Your rights are checked at each use.',
  created: 'Token “{{name}}” created',
  shownOnce: 'Copy it now: it will not be shown again, and leaving this page loses it.',
  done: 'I have copied the token',
  empty: 'No token.',
  endsWith: 'ends with {{last4}}',
  id: 'id {{id}}',
  dates: 'Created {{created}} · expires {{expires}} · last used: {{used}}',
  never: 'never',
  states: { active: 'Active', expired: 'Expired', revoked: 'Revoked' },
  revoke: 'Revoke',
  revoked: 'Token “{{name}}” revoked',
  confirmTitle: 'Revoke the token',
  confirm: 'Revoke “{{name}}”? Programs that use it will be refused. This cannot be undone.',
  ofUserTitle: 'Personal tokens',
  ofUserDescription: 'Names and dates of this person’s tokens. Their value is kept nowhere.',
  longest_one: 'A token lasts {{count}} day at most.',
  longest_other: 'A token lasts {{count}} days at most.',
  errors: {
    lifetime_one: 'Lifetime refused: {{count}} day at most.',
    lifetime_other: 'Lifetime refused: {{count}} days at most.',
    limit: 'Maximum number of active tokens reached: revoke one first.',
    invalid: 'Name or lifetime refused. The installation sets the longest lifetime.',
    browserOnly: 'Tokens are managed only from your own session, in your own organization.',
    forbidden: 'You are not allowed to do this.',
    stale: 'The list could not be read again, it may be out of date: {{detail}}',
    failed: 'The operation failed: {{detail}}',
  },
};
