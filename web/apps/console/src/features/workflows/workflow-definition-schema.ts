// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import { keepingCurrent, labelsSchema, validateCron } from '@/components/patterns';
import {
  cronNeedsInfrastructure,
  validRetries,
  validRetryDelay,
} from '@/features/orchestration/orchestration-forms';

const workflowName = z.custom<string>(
  (value) => typeof value === 'string' && /^[a-z0-9][a-z0-9-]{1,62}$/u.test(value),
  'invalidName',
);

export const definitionSchema = (current: string | undefined) =>
  z
    .object({
      name: keepingCurrent(current, workflowName),
      cronExpression: z.unknown().optional(),
      scheduleType: z.unknown().optional(),
      infrastructureId: z.unknown().optional(),
      labels: labelsSchema,
    })
    .passthrough()
    .refine(
      (values) =>
        values.scheduleType !== 'cron' ||
        (typeof values.cronExpression === 'string' && validateCron(values.cronExpression) === null),
      { path: ['cronExpression'], message: 'invalidCron' },
    )
    // A scheduled workflow creates its runs on its own: without infrastructure, every due time ends in 400.
    .refine(cronNeedsInfrastructure, { path: ['infrastructureId'], message: 'required' })
    // Step retries (2026-10-10): 0-10 attempts, 0-86,400 s of delay — contract bounds.
    .superRefine((values, context) => {
      for (const [key, value] of Object.entries(values)) {
        if (key.startsWith('retries:') && !validRetries(value))
          context.addIssue({ code: 'custom', path: [key], message: 'invalid' });
        if (key.startsWith('retryDelay:') && !validRetryDelay(value))
          context.addIssue({ code: 'custom', path: [key], message: 'invalid' });
      }
    });
