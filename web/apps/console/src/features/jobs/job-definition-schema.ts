// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import { keepingCurrent, validateCron } from '@/components/patterns';
import { cronNeedsInfrastructure } from '@/features/orchestration/orchestration-forms';

const jobName = z.custom<string>(
  (value) => typeof value === 'string' && /^[a-z0-9][a-z0-9-]{1,62}$/u.test(value),
  'invalidName',
);

export const definitionSchema = (current: string | undefined) =>
  z
    .object({
      name: keepingCurrent(current, jobName),
      timeoutSeconds: z.custom<number>((value) => typeof value === 'number' && value > 0, 'positive'),
      maxRetries: z.custom<number>((value) => typeof value === 'number' && value >= 0, 'positive'),
      cronExpression: z.unknown().optional(),
      scheduleType: z.unknown().optional(),
      infrastructureId: z.unknown().optional(),
    })
    .refine(
      (values) =>
        values.scheduleType !== 'cron' ||
        (typeof values.cronExpression === 'string' && validateCron(values.cronExpression) === null),
      { path: ['cronExpression'], message: 'invalidCron' },
    )
    // A scheduled job creates its runs on its own: without infrastructure, every due date ends in a 400.
    .refine(cronNeedsInfrastructure, { path: ['infrastructureId'], message: 'required' });
