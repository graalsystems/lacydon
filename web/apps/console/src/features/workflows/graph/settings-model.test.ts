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

describe('réglages : planification et SLA', () => {
  it('valeurs plates du panneau, infrastructure par défaut pour un workflow manuel', () => {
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
    expect(settingsValues({ name: 'x', schedule: { type: 'once' } }, 'inf_seule')).toMatchObject({
      scheduleType: 'once',
      infrastructureId: 'inf_seule',
    });
  });

  it('la planification repart de celle chargée : manuel puis cron ne perd pas le device', () => {
    const values = settingsValues(cron);
    const manual = withSchedule(cron, { ...values, scheduleType: 'once' }, cron.schedule);
    expect(manual.schedule).toEqual({ type: 'once' });
    const back = withSchedule(manual, { ...values, cronExpression: '0 7 * * *' }, cron.schedule);
    expect(back.schedule).toEqual({ ...cron.schedule, cron_expression: '0 7 * * *' });
  });

  it('un cron sans infrastructure prend la seule utilisable, jamais une parmi plusieurs', () => {
    const bare: ContractWorkflow = { name: 'x', schedule: { type: 'cron', cron_expression: '0 6 * * *' } };
    expect(withSoleInfrastructure(bare, [{ value: 'inf_seule' }]).schedule).toMatchObject({
      infrastructure_id: 'inf_seule',
    });
    expect(withSoleInfrastructure(bare, [{ value: 'a' }, { value: 'b' }])).toBe(bare);
    expect(withSoleInfrastructure(cron, [{ value: 'autre' }])).toBe(cron);
  });

  it('un seuil vide est retiré, un SLA sans seuil disparaît', () => {
    const slower = withSla(cron, 'slaSlowFactor', 3);
    expect(slower['sla']).toEqual({ max_age_seconds: 7200, slow_factor: 3 });
    const none = withSla(withSla(slower, 'slaSlowFactor', undefined), 'slaMaxAge', undefined);
    expect('sla' in none).toBe(false);
  });

  it('chaque problème des réglages trouve son champ', () => {
    expect(settingsFieldOf('schedule.cron_expression')).toBe('cronExpression');
    expect(settingsFieldOf('schedule.infrastructure_id')).toBe('infrastructureId');
    expect(settingsFieldOf('sla.timeout_fraction')).toBe('slaTimeoutFraction');
    expect(settingsFieldOf('inputs.2.default')).toBe('input.2.default');
    expect(settingsFieldOf('tasks')).toBeUndefined();
  });
});

describe('réglages : notifications', () => {
  const settings: ContractWorkflow = {
    name: 'conso',
    notifications: {
      on_failure: [{ type: 'webhook', id: 'ntf_1', url: 'https://hooks.example/a', secret: 'chut' }],
      on_alert: [{ type: 'mail', to: 'ops@example.com' }],
    },
  };

  it('les quatre listes, on_alert comprise, et un libellé pour chacune', () => {
    expect(notificationRows(settings['notifications']).map((row) => row.event)).toEqual([
      'on_failure',
      'on_alert',
    ]);
    for (const event of WORKFLOW_NOTIFICATION_EVENTS)
      expect(workflowEditorFr.notifications.events[event]).toBeTruthy();
  });

  it('ajouter, retirer : aucun secret ne repart, une liste vide disparaît', () => {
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

  it('les secrets rendus une fois par la réponse d’un enregistrement', () => {
    expect(revealedWorkflowSecrets(settings['notifications'])).toEqual([
      { id: 'ntf_1', event: 'on_failure', url: 'https://hooks.example/a', secret: 'chut' },
    ]);
    expect(revealedWorkflowSecrets(undefined)).toEqual([]);
  });
});

describe('réglages : étiquettes', () => {
  const base = { name: 'wf', labels: { domaine: 'energie' } } as ContractWorkflow;

  it('valeur initiale = étiquettes du workflow ; un problème sur `labels` va au champ', () => {
    expect(settingsValues(base)['wfLabels']).toEqual({ domaine: 'energie' });
    expect(settingsFieldOf('labels')).toBe('wfLabels');
  });

  it('saisir remplace, vider retire le champ (jamais `{}`)', () => {
    expect(withLabels(base, { domaine: 'reseau', equipe: 'prevision' }).labels).toEqual({
      domaine: 'reseau',
      equipe: 'prevision',
    });
    expect('labels' in withLabels(base, {})).toBe(false);
  });
});
