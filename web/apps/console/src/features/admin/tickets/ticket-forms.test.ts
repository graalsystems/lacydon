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
  it('titre et gravité exigés ; une ressource se désigne entière (type ET identifiant)', () => {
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

  it('l’identifiant de la ressource n’apparaît qu’une fois le type choisi', () => {
    const field = ticketCreateFields(t).find((candidate) => candidate.name === 'resourceId')!;
    expect(field.visibleWhen?.({ resourceType: '' })).toBe(false);
    expect(field.visibleWhen?.({ resourceType: 'job' })).toBe(true);
  });

  it('corps `Ticket` : `details.type = issue`, sans ressource si aucune n’est désignée', () => {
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
        description: 'Depuis 9 h.',
      }),
    ).toEqual({
      title: 'x',
      description: 'Depuis 9 h.',
      details: { type: 'issue', severity: 'p3_critical', resource_type: 'job', resource_id: 'job_8f2c' },
    });
  });

  it('définition : un JSON Patch sur le titre seul ; une description vidée est retirée', () => {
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

describe('demande d’augmentation d’un quota', () => {
  const schema = quotaIncreaseSchema(t, 64);

  it('une limite entière, au-dessus de l’actuelle, et une justification', () => {
    expect(schema.safeParse({ newValue: 96, reason: 'Consolidation du lundi.' }).success).toBe(true);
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

  it('ticket `quota` : `scope` = la CLÉ du quota, `new_value` = la limite demandée', () => {
    expect(
      toQuotaTicketPayload(
        { key: 'runs.cpu.max', limit: 12 },
        { newValue: 96, reason: ' Lundi. ' },
        'Relever le quota',
      ),
    ).toEqual({
      title: 'Relever le quota',
      description: 'Lundi.',
      details: { type: 'quota', scope: 'runs.cpu.max', new_value: 96 },
    });
  });
});
