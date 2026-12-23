// SPDX-License-Identifier: Apache-2.0
import { addStep, connectSteps, toDefinition, writeValue } from '@/features/workflows/graph/workflow-graph';
import { db, MOCK_COMPLETE_RUN_ID, MOCK_COMPLETE_WORKFLOW_ID, MOCK_PROJECT_ID } from './db';
import type { OrchestrationCase } from './handlers.contract.orchestration';

/**
 * Contract test cases for complete workflows (ADR 0102): validation without writing, decision
 * of an approval, attempts with `outputs` / `progress`, creation of a definition produced by
 * the graph editor and launch with parameters (`handlers.contract.test.ts` adds them to `CASES`).
 */
const JSON_TYPE = 'application/json';
const vnd = (resource: string) => `application/vnd.graal.systems.v1.${resource}+json`;

/** A fan-out / fan-in definition, as the editor sends it (positions included). */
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
      return { ...step, task: { ...step.task, prompt: 'Summarize {{ steps["job-1"].outputs | json }}' } };
    return step;
  });
  return toDefinition(
    {
      name: 'conso-graph',
      schedule: { type: 'once' },
      max_parallel_tasks: 4,
      inputs: [{ name: 'mois', type: 'date', required: true }],
    },
    steps,
  );
}

export const WORKFLOWS_CONTRACT_DEFECTS: Record<string, { proof: string; symptom: string }> = {
  'run a workflow with parameters': {
    proof:
      'WorkflowHandler#createRunForWorkflow: 201, jobrun media type, WorkflowRun body — the contract declares ' +
      'the workflowrun media type',
    symptom: 'media type "application/vnd.graal.systems.v1.jobrun+json" not declared',
  },
};

export function workflowsCases(): OrchestrationCase[] {
  return [
    {
      name: 'W full workflow (inputs, positions, ADR 0102 steps)',
      method: 'GET',
      path: `/workflows/${MOCK_COMPLETE_WORKFLOW_ID}`,
      status: 200,
    },
    {
      name: 'W attempts with outputs and progress',
      method: 'GET',
      path: `/workflows/${MOCK_COMPLETE_WORKFLOW_ID}/runs/${MOCK_COMPLETE_RUN_ID}/steps`,
      status: 200,
    },
    {
      name: 'W validate a definition from the editor',
      method: 'POST',
      path: `/projects/${MOCK_PROJECT_ID}/workflows/validate`,
      body: editorDefinition(),
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'W validate a refused definition',
      method: 'POST',
      path: `/projects/${MOCK_PROJECT_ID}/workflows/validate`,
      body: {
        name: 'cycle',
        tasks: [
          { name: 'a', type: 'job', ref: 'unknown', depends: ['b'] },
          { name: 'b', type: 'job', ref: 'job_8f2c', depends: ['a'] },
        ],
      },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'W validate in an unknown project',
      method: 'POST',
      path: '/projects/unknown/workflows/validate',
      body: { name: 'x', tasks: [] },
      contentType: JSON_TYPE,
      status: 404,
    },
    {
      name: 'W create the workflow from the editor',
      method: 'POST',
      path: `/projects/${MOCK_PROJECT_ID}/workflows`,
      body: editorDefinition(),
      contentType: vnd('workflow'),
      status: 201,
    },
    {
      name: 'W approve a pending step',
      method: 'POST',
      path: `/workflows/${MOCK_COMPLETE_WORKFLOW_ID}/runs/${MOCK_COMPLETE_RUN_ID}/steps/validation/decision`,
      body: { approved: true, comment: 'Chiffres conformes.' },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'W decide a step that is not waiting',
      method: 'POST',
      path: `/workflows/${MOCK_COMPLETE_WORKFLOW_ID}/runs/${MOCK_COMPLETE_RUN_ID}/steps/ai-summary/decision`,
      body: { approved: false },
      contentType: JSON_TYPE,
      status: 409,
    },
    {
      name: 'W history of definitions',
      method: 'GET',
      path: `/workflows/${MOCK_COMPLETE_WORKFLOW_ID}/revisions`,
      status: 200,
    },
    {
      name: 'W a revision with its definition',
      method: 'GET',
      path: `/workflows/${MOCK_COMPLETE_WORKFLOW_ID}/revisions/1`,
      status: 200,
    },
    {
      name: 'W an unknown revision',
      method: 'GET',
      path: `/workflows/${MOCK_COMPLETE_WORKFLOW_ID}/revisions/99`,
      status: 404,
    },
    {
      name: 'W history of an unknown workflow',
      method: 'GET',
      path: '/workflows/unknown/revisions',
      status: 404,
    },
    {
      name: 'W four-eyes approval decided by the launcher',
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
      name: 'run a workflow with parameters',
      method: 'POST',
      path: `/workflows/${MOCK_COMPLETE_WORKFLOW_ID}/runs`,
      body: { infrastructure_id: 'inf_graal_run', parameters: ['mois=2026-10-01', 'mode=complete'] },
      contentType: vnd('workflowrun'),
      status: 201,
    },
  ];
}
