// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { describe, expect, it } from 'vitest';
import type { ContractWorkflowInput, ContractWorkflowRunStep } from '@/api/contract';
import { groupRunSteps, parseTaskName, waitingApprovals } from './run-steps';
import { inputFields, inputInitialValues, inputKey, inputsSchema, toRunParameters } from './workflow-inputs';

const t = ((key: string) => key) as unknown as TFunction;

describe('éléments d’un éventail et statut par étape', () => {
  const attempt = (
    task_name: string,
    attempt: number,
    status: string,
    extra: Partial<ContractWorkflowRunStep> = {},
  ) => ({
    task_name,
    attempt,
    status,
    ...extra,
  });

  it('regroupe les lignes <étape>[i] sous leur étape, reprises comprises', () => {
    expect(parseTaskName('extraire[12]')).toEqual({ step: 'extraire', index: 12 });
    expect(parseTaskName('a[b]')).toEqual({ step: 'a[b]' });
    const views = groupRunSteps(
      [
        attempt('extraire[1]', 2, 'succeeded'),
        attempt('extraire[0]', 1, 'succeeded'),
        attempt('extraire[1]', 1, 'failed'),
        attempt('lister', 1, 'succeeded', { outputs: { n: 2 } }),
      ],
      [
        { name: 'lister', type: 'http' },
        { name: 'extraire', type: 'job' },
        { name: 'publier', type: 'job' },
      ],
    );
    const extraire = views.get('extraire')!;
    expect(extraire.items.map((item) => [item.index, item.status, item.attempts.length])).toEqual([
      [0, 'succeeded', 1],
      [1, 'succeeded', 2],
    ]);
    // Pas encore de ligne propre à l'étape : son statut vient de ses éléments.
    expect(extraire.status).toBe('succeeded');
    expect(views.get('lister')!.latest?.outputs).toEqual({ n: 2 });
    expect(views.get('publier')!.status).toBe('queued');
  });

  it('un élément en échec fait échouer l’éventail ; la ligne de l’étape fait foi quand elle existe', () => {
    const failing = groupRunSteps(
      [attempt('x[0]', 1, 'failed'), attempt('x[1]', 1, 'running')],
      [{ name: 'x' }],
    );
    expect(failing.get('x')!.status).toBe('failed');
    const own = groupRunSteps([attempt('x[0]', 1, 'failed'), attempt('x', 1, 'running')], [{ name: 'x' }]);
    expect(own.get('x')!.status).toBe('running');
  });

  it('une approbation en cours attend une décision', () => {
    const views = groupRunSteps(
      [attempt('ok', 1, 'running', { progress: 'waiting for approval' }), attempt('job', 1, 'running')],
      [
        { name: 'ok', type: 'approval' },
        { name: 'job', type: 'job' },
      ],
    );
    expect(waitingApprovals(views).map((view) => view.name)).toEqual(['ok']);
  });
});

describe('formulaire de lancement généré depuis les inputs', () => {
  const inputs: ContractWorkflowInput[] = [
    { name: 'mois', type: 'date', required: true },
    { name: 'mode', enum: ['complet', 'incremental'], default: 'incremental' },
    { name: 'seuil', type: 'number', default: '1000' },
    { name: 'publier', type: 'boolean', default: 'true' },
    { name: 'regions', type: 'json' },
  ];

  it('un champ par type : date en texte, enum en liste, booléen en interrupteur, JSON en zone de texte', () => {
    expect(inputFields(t, inputs).map((field) => [field.name, field.kind, field.required ?? false])).toEqual([
      [inputKey('mois'), 'text', true],
      [inputKey('mode'), 'select', false],
      [inputKey('seuil'), 'text', false],
      [inputKey('publier'), 'switch', false],
      [inputKey('regions'), 'textarea', false],
    ]);
    expect(inputInitialValues(inputs)).toEqual({
      [inputKey('mois')]: '',
      [inputKey('mode')]: 'incremental',
      [inputKey('seuil')]: '1000',
      [inputKey('publier')]: true,
      [inputKey('regions')]: '',
    });
  });

  it('refuse un obligatoire vide et une valeur hors type ; rend les paramètres nom=valeur', () => {
    const schema = inputsSchema(t, inputs);
    const invalid = schema.safeParse({
      ...inputInitialValues(inputs),
      [inputKey('seuil')]: 'dix',
      [inputKey('regions')]: '[',
    });
    expect(
      invalid.success ? [] : invalid.error.issues.map((issue) => [issue.path[0], issue.message]),
    ).toEqual([
      [inputKey('mois'), 'required'],
      [inputKey('seuil'), 'workflowEditor.launch.invalid.number'],
      [inputKey('regions'), 'workflowEditor.launch.invalid.json'],
    ]);
    const values = {
      ...inputInitialValues(inputs),
      [inputKey('mois')]: '2026-10-01',
      [inputKey('publier')]: false,
    };
    expect(schema.safeParse(values).success).toBe(true);
    expect(toRunParameters(inputs, values)).toEqual([
      'mois=2026-10-01',
      'mode=incremental',
      'seuil=1000',
      'publier=false',
    ]);
  });
});
