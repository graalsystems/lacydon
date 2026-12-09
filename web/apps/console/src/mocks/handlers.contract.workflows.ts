// SPDX-License-Identifier: Apache-2.0
import { addStep, connectSteps, toDefinition, writeValue } from '@/features/workflows/graph/workflow-graph';
import { db, MOCK_COMPLETE_RUN_ID, MOCK_COMPLETE_WORKFLOW_ID, MOCK_PROJECT_ID } from './db';
import type { OrchestrationCase } from './handlers.contract.orchestration';

/**
 * Cas du test de contrat pour les workflows complets (ADR 0102) : validation sans écriture, décision
 * d'une approbation, tentatives avec `outputs` / `progress`, création d'une définition produite par
 * l'éditeur de graphe et lancement avec paramètres (`handlers.contract.test.ts` les ajoute à `CASES`).
 */
const JSON_TYPE = 'application/json';
const vnd = (resource: string) => `application/vnd.graal.systems.v1.${resource}+json`;

/** Une définition à fan-out / fan-in, telle que l'éditeur l'envoie (positions comprises). */
export function editorDefinition() {
  let steps = addStep([], 'http', { x: 40, y: 40 }).steps;
  steps = addStep(steps, 'job', { x: 340, y: 40 }).steps;
  steps = addStep(steps, 'agent', { x: 640, y: 0 }).steps;
  steps = addStep(steps, 'approval', { x: 640, y: 120 }).steps;
  const [http, job, agent, approval] = steps.map((step) => step.id) as [string, string, string, string];
  steps = connectSteps(connectSteps(connectSteps(steps, http, job), job, agent), job, approval);
  steps = steps.map((step) => {
    if (step.id === http)
      return { ...step, task: writeValue(step.task, 'url', 'https://odre.opendatasoft.com/api', 'text') };
    if (step.id === job)
      return {
        ...step,
        task: {
          ...step.task,
          ref: 'job_8f2c',
          for_each: '{{ steps["http-1"].outputs.body.regions }}',
          parameters: ['region={{ item }}'],
        },
      };
    if (step.id === agent)
      return { ...step, task: { ...step.task, prompt: 'Résume {{ steps["job-1"].outputs | json }}' } };
    return step;
  });
  return toDefinition(
    {
      name: 'conso-graphe',
      schedule: { type: 'once' },
      max_parallel_tasks: 4,
      inputs: [{ name: 'mois', type: 'date', required: true }],
    },
    steps,
  );
}

export const WORKFLOWS_CONTRACT_DEFECTS: Record<string, { proof: string; symptom: string }> = {
  'lancer un workflow avec paramètres': {
    proof:
      'WorkflowHandler#createRunForWorkflow : 201, média jobrun, corps WorkflowRun — le contrat déclare ' +
      'le média workflowrun',
    symptom: 'média type « application/vnd.graal.systems.v1.jobrun+json » non déclaré',
  },
};

export function workflowsCases(): OrchestrationCase[] {
  return [
    {
      name: 'W workflow complet (inputs, positions, étapes ADR 0102)',
      method: 'GET',
      path: `/workflows/${MOCK_COMPLETE_WORKFLOW_ID}`,
      status: 200,
    },
    {
      name: 'W tentatives avec sorties et progression',
      method: 'GET',
      path: `/workflows/${MOCK_COMPLETE_WORKFLOW_ID}/runs/${MOCK_COMPLETE_RUN_ID}/steps`,
      status: 200,
    },
    {
      name: 'W valider une définition de l’éditeur',
      method: 'POST',
      path: `/projects/${MOCK_PROJECT_ID}/workflows/validate`,
      body: editorDefinition(),
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'W valider une définition refusée',
      method: 'POST',
      path: `/projects/${MOCK_PROJECT_ID}/workflows/validate`,
      body: {
        name: 'cycle',
        tasks: [
          { name: 'a', type: 'job', ref: 'inconnu', depends: ['b'] },
          { name: 'b', type: 'job', ref: 'job_8f2c', depends: ['a'] },
        ],
      },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'W valider dans un projet inconnu',
      method: 'POST',
      path: '/projects/inconnu/workflows/validate',
      body: { name: 'x', tasks: [] },
      contentType: JSON_TYPE,
      status: 404,
    },
    {
      name: 'W créer le workflow de l’éditeur',
      method: 'POST',
      path: `/projects/${MOCK_PROJECT_ID}/workflows`,
      body: editorDefinition(),
      contentType: vnd('workflow'),
      status: 201,
    },
    {
      name: 'W approuver une étape en attente',
      method: 'POST',
      path: `/workflows/${MOCK_COMPLETE_WORKFLOW_ID}/runs/${MOCK_COMPLETE_RUN_ID}/steps/validation/decision`,
      body: { approved: true, comment: 'Chiffres conformes.' },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'W décider une étape qui n’attend pas',
      method: 'POST',
      path: `/workflows/${MOCK_COMPLETE_WORKFLOW_ID}/runs/${MOCK_COMPLETE_RUN_ID}/steps/resume-ia/decision`,
      body: { approved: false },
      contentType: JSON_TYPE,
      status: 409,
    },
    {
      name: 'W historique des définitions',
      method: 'GET',
      path: `/workflows/${MOCK_COMPLETE_WORKFLOW_ID}/revisions`,
      status: 200,
    },
    {
      name: 'W une révision avec sa définition',
      method: 'GET',
      path: `/workflows/${MOCK_COMPLETE_WORKFLOW_ID}/revisions/1`,
      status: 200,
    },
    {
      name: 'W une révision inconnue',
      method: 'GET',
      path: `/workflows/${MOCK_COMPLETE_WORKFLOW_ID}/revisions/99`,
      status: 404,
    },
    {
      name: 'W historique d’un workflow inconnu',
      method: 'GET',
      path: '/workflows/inconnu/revisions',
      status: 404,
    },
    {
      name: 'W approbation à quatre yeux décidée par le lanceur',
      method: 'POST',
      path: `/workflows/${MOCK_COMPLETE_WORKFLOW_ID}/runs/${MOCK_COMPLETE_RUN_ID}/steps/validation/decision`,
      body: { approved: true },
      contentType: JSON_TYPE,
      status: 403,
      setup: () => {
        const task = db
          .workflow(MOCK_COMPLETE_WORKFLOW_ID)
          ?.tasks?.find((item) => item.name === 'validation');
        if (task) task['forbid_self_approval'] = true;
      },
    },
    {
      name: 'lancer un workflow avec paramètres',
      method: 'POST',
      path: `/workflows/${MOCK_COMPLETE_WORKFLOW_ID}/runs`,
      body: { infrastructure_id: 'inf_graal_run', parameters: ['mois=2026-10-01', 'mode=complet'] },
      contentType: vnd('workflowrun'),
      status: 201,
    },
  ];
}
