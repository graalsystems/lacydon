// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import { describe, expect, it } from 'vitest';
import { issues, t } from '../shared/form-test-kit';
import {
  quotaIncreaseFields,
  quotaIncreaseSchema,
  ticketCreateFields,
  ticketCreateSchema,
  ticketDefaults,
  ticketEditSchema,
  toQuotaTicketPayload,
  toTicketEditPayload,
  toTicketPayload,
} from './ticket-forms';

describe('ticket d’incident', () => {
  it('title and severity required; a resource is designated in full (type AND id)', () => {
    expect(issues(ticketCreateSchema.safeParse(ticketDefaults()))).toEqual({ title: 'required' });
    expect(ticketCreateSchema.safeParse({ ...ticketDefaults(), title: 'Run bloqué' }).success).toBe(true);
    expect(issues(ticketCreateSchema.safeParse({ ...ticketDefaults(), title: 'x', severity: 'p9' }))).toEqual(
      {
        severity: 'required',
      },
    );
    expect(
      issues(
        ticketCreateSchema.safeParse({
          ...ticketDefaults(),
          title: 'x',
          resourceType: 'job',
          resourceId: ' ',
        }),
      ),
    ).toEqual({ resourceId: 'required' });
    expect(issues(ticketCreateSchema.safeParse({ ...ticketDefaults(), title: 'x'.repeat(129) }))).toEqual({
      title: 'tooLong',
    });
  });

  it('the resource id appears only once the type is chosen', () => {
    const field = ticketCreateFields(t).find((candidate) => candidate.name === 'resourceId')!;
    expect(field.visibleWhen?.({ resourceType: '' })).toBe(false);
    expect(field.visibleWhen?.({ resourceType: 'job' })).toBe(true);
  });

  it('the `Ticket` body: `details.type = issue`, without a resource if none is designated', () => {
    expect(toTicketPayload({ ...ticketDefaults(), title: ' Run bloqué ', description: '' })).toEqual({
      title: 'Run bloqué',
      details: { type: 'issue', severity: 'p2_moderate' },
    });
    expect(
      toTicketPayload({
        ...ticketDefaults(),
        title: 'x',
        severity: 'p3_critical',
        resourceType: 'job',
        resourceId: ' job_8f2c ',
        description: 'Since 9 am.',
      }),
    ).toEqual({
      title: 'x',
      description: 'Since 9 am.',
      details: { type: 'issue', severity: 'p3_critical', resource_type: 'job', resource_id: 'job_8f2c' },
    });
  });

  it('definition: a JSON Patch on the title only; an emptied description is removed', () => {
    const ticket = { id: 'tkt_1', title: 'Ancien', description: 'Texte', status: 'OPEN' };
    expect(ticketEditSchema.safeParse({ title: '' }).success).toBe(false);
    expect(
      toJsonPatch(ticket, toTicketEditPayload(ticket, { title: 'Nouveau', description: 'Texte' })),
    ).toEqual([{ op: 'replace', path: '/title', value: 'Nouveau' }]);
    expect(toJsonPatch(ticket, toTicketEditPayload(ticket, { title: 'Ancien', description: '' }))).toEqual([
      { op: 'remove', path: '/description' },
    ]);
  });
});

describe('quota increase request', () => {
  const schema = quotaIncreaseSchema(t, 64);

  it('an integer limit, above the current one, and a justification', () => {
    expect(schema.safeParse({ newValue: 96, reason: 'Monday consolidation.' }).success).toBe(true);
    expect(issues(schema.safeParse({ newValue: undefined, reason: '' }))).toEqual({
      newValue: 'required',
      reason: 'required',
    });
    expect(issues(schema.safeParse({ newValue: 64, reason: 'x' }))).toEqual({
      newValue: 'admin.quotas.errors.aboveLimit:64',
    });
    expect(issues(schema.safeParse({ newValue: 70.5, reason: 'x' }))).toEqual({
      newValue: 'admin.quotas.errors.integer',
    });
    expect(quotaIncreaseFields(t, 64)[0]?.min).toBe(65);
  });

  it('the `quota` ticket: `scope` = the quota KEY, `new_value` = the requested limit', () => {
    expect(
      toQuotaTicketPayload(
        { key: 'runs.cpu.max', limit: 12 },
        { newValue: 96, reason: ' Monday. ' },
        'Raise the quota',
      ),
    ).toEqual({
      title: 'Raise the quota',
      description: 'Monday.',
      details: { type: 'quota', scope: 'runs.cpu.max', new_value: 96 },
    });
  });
});
