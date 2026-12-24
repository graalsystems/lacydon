// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import type { ContractWorkflow } from '@/api/contract';
import { workflowEditorFr } from '@/i18n/locales/workflow-editor.fr';
import {
  notificationRows,
  revealedWorkflowSecrets,
  settingsFieldOf,
  withLabels,
  settingsValues,
  withNotificationAdded,
  withNotificationRemoved,
  withSchedule,
  withSla,
  withSoleInfrastructure,
  WORKFLOW_NOTIFICATION_EVENTS,
} from './settings-model';

const cron: ContractWorkflow = {
  name: 'conso',
  schedule: {
    type: 'cron',
    cron_expression: '0 6 * * *',
    timezone: 'Europe/Paris',
    infrastructure_id: 'inf_a',
    device_id: 'dev_1',
  },
  sla: { max_age_seconds: 7200 },
};

describe('settings: schedule and SLA', () => {
  it('flat values of the panel, default infrastructure for a manual workflow', () => {
    expect(settingsValues(cron)).toMatchObject({
      wfName: 'conso',
      scheduleType: 'cron',
      cronExpression: '0 6 * * *',
      infrastructureId: 'inf_a',
      timezone: 'Europe/Paris',
      catchUp: 'last',
      slaMaxAge: 7200,
      slaSlowFactor: undefined,
    });
    expect(settingsValues({ name: 'x', schedule: { type: 'once' } }, 'inf_alone')).toMatchObject({
      scheduleType: 'once',
      infrastructureId: 'inf_alone',
    });
  });

  it('the schedule starts from the loaded one: manual then cron does not lose the device', () => {
    const values = settingsValues(cron);
    const manual = withSchedule(cron, { ...values, scheduleType: 'once' }, cron.schedule);
    expect(manual.schedule).toEqual({ type: 'once' });
    const back = withSchedule(manual, { ...values, cronExpression: '0 7 * * *' }, cron.schedule);
    expect(back.schedule).toEqual({ ...cron.schedule, cron_expression: '0 7 * * *' });
  });

  it('a cron without infrastructure takes the only usable one, never one among several', () => {
    const bare: ContractWorkflow = { name: 'x', schedule: { type: 'cron', cron_expression: '0 6 * * *' } };
    expect(withSoleInfrastructure(bare, [{ value: 'inf_alone' }]).schedule).toMatchObject({
      infrastructure_id: 'inf_alone',
    });
    expect(withSoleInfrastructure(bare, [{ value: 'a' }, { value: 'b' }])).toBe(bare);
    expect(withSoleInfrastructure(cron, [{ value: 'other' }])).toBe(cron);
  });

  it('an empty threshold is removed, an SLA without a threshold disappears', () => {
    const slower = withSla(cron, 'slaSlowFactor', 3);
    expect(slower['sla']).toEqual({ max_age_seconds: 7200, slow_factor: 3 });
    const none = withSla(withSla(slower, 'slaSlowFactor', undefined), 'slaMaxAge', undefined);
    expect('sla' in none).toBe(false);
  });

  it('each settings problem finds its field', () => {
    expect(settingsFieldOf('schedule.cron_expression')).toBe('cronExpression');
    expect(settingsFieldOf('schedule.infrastructure_id')).toBe('infrastructureId');
    expect(settingsFieldOf('sla.timeout_fraction')).toBe('slaTimeoutFraction');
    expect(settingsFieldOf('inputs.2.default')).toBe('input.2.default');
    expect(settingsFieldOf('tasks')).toBeUndefined();
  });
});

describe('settings: notifications', () => {
  const settings: ContractWorkflow = {
    name: 'conso',
    notifications: {
      on_failure: [{ type: 'webhook', id: 'ntf_1', url: 'https://hooks.example/a', secret: 'chut' }],
      on_alert: [{ type: 'mail', to: 'ops@example.com' }],
    },
  };

  it('the four lists, on_alert included, and a label for each', () => {
    expect(notificationRows(settings['notifications']).map((row) => row.event)).toEqual([
      'on_failure',
      'on_alert',
    ]);
    for (const event of WORKFLOW_NOTIFICATION_EVENTS)
      expect(workflowEditorFr.notifications.events[event]).toBeTruthy();
  });

  it('add, remove: no secret is sent back, an empty list disappears', () => {
    const added = withNotificationAdded(settings, 'on_start', { type: 'mail', to: 'a@b.fr' });
    expect(added['notifications']).toEqual({
      on_failure: [{ type: 'webhook', id: 'ntf_1', url: 'https://hooks.example/a' }],
      on_alert: [{ type: 'mail', to: 'ops@example.com' }],
      on_start: [{ type: 'mail', to: 'a@b.fr' }],
    });
    const removed = withNotificationRemoved(
      withNotificationRemoved(settings, 'on_failure', 0),
      'on_alert',
      0,
    );
    expect('notifications' in removed).toBe(false);
  });

  it('the secrets returned once by the response of a save', () => {
    expect(revealedWorkflowSecrets(settings['notifications'])).toEqual([
      { id: 'ntf_1', event: 'on_failure', url: 'https://hooks.example/a', secret: 'chut' },
    ]);
    expect(revealedWorkflowSecrets(undefined)).toEqual([]);
  });
});

describe('settings: labels', () => {
  const base = { name: 'wf', labels: { domain: 'energie' } } as ContractWorkflow;

  it('initial value = workflow labels; a problem on `labels` goes to the field', () => {
    expect(settingsValues(base)['wfLabels']).toEqual({ domain: 'energie' });
    expect(settingsFieldOf('labels')).toBe('wfLabels');
  });

  it('typing replaces, emptying removes the field (never `{}`)', () => {
    expect(withLabels(base, { domain: 'reseau', team: 'prevision' }).labels).toEqual({
      domain: 'reseau',
      team: 'prevision',
    });
    expect('labels' in withLabels(base, {})).toBe(false);
  });
});
