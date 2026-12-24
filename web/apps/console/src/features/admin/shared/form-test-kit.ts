// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';

/**
 * Tools of the lot L5 form tests (same convention as `access-forms.test.ts`):
 *   - test `t`: returns the key, followed by the variables — enough to check WHICH message goes out;
 *   - `issues`: the errors of a `safeParse`, by path.
 */
export const t = ((key: string, options?: Record<string, unknown>) =>
  options && Object.keys(options).length > 0
    ? `${key}:${Object.values(options).map(String).join(',')}`
    : key) as unknown as TFunction;

export const issues = (result: {
  success: boolean;
  error?: { issues: { path: PropertyKey[]; message: string }[] };
}) => Object.fromEntries((result.error?.issues ?? []).map((issue) => [issue.path.join('.'), issue.message]));
