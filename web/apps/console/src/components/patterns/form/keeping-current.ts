// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';

const trimmed = (value: unknown) => (typeof value === 'string' ? value.trim() : value);

/**
 * The rule of a field of an EDIT form, where the value already there is accepted as it is: the API took
 * it, and somebody who saves a description has not touched it. A changed value follows `rule`.
 * Without `current` (creation), this is `rule`.
 *
 * The refusal is added as a check, not as a wrong type: the checks of the whole object (cron,
 * infrastructure) still run.
 */
export function keepingCurrent(current: unknown, rule: z.ZodType) {
  return z.custom<string>().superRefine((value, context) => {
    if (typeof current === 'string' && trimmed(value) === current.trim()) return;
    const result = rule.safeParse(value);
    if (!result.success) context.addIssue({ code: 'custom', message: result.error.issues[0]!.message });
  });
}
