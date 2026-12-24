// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import {
  toWorkspaceEditPayload,
  toWorkspacePayload,
  workspaceDefaults,
  workspaceEditValues,
} from '@/features/admin/workspaces/workspace-forms';
import { templateDefaults, toTemplateValues } from '@/features/editor/templates/template-forms';
import { INSTANCE_TYPES, MOCK_PROJECT_ID } from './db';
import { renderTemplate, TEMPLATES } from './lowcode-db';
import { MOCK_JOB_ID, MOCK_WORKFLOW_ID } from './social-db';

/**
 * Contract test cases for the three panels of 2026-10-06 (`handlers.contract.test.ts` adds them
 * to `CASES`): social (#52), attachable and startable workspaces (#55), gallery of
 * low-code templates and actions (#54). The request bodies come from the SAME encoders as the screens
 * (workspace and template forms): what the console sends is validated against the contract.
 */
export type SocialCase = {
  name: string;
  method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';
  path: string;
  query?: string;
  body?: unknown;
  contentType?: string;
  headers?: Record<string, string>;
  status: number;
};

const JSON_TYPE = 'application/json';
const vnd = (resource: string) => `application/vnd.graal.systems.v1.${resource}+json`;
const CATALOGS = {
  instanceTypes: INSTANCE_TYPES.map((type) => ({ value: type.id, label: type.id })),
  infrastructures: [{ value: 'inf_graal_run', label: 'graal-run' }],
  projects: [{ value: MOCK_PROJECT_ID, label: 'conso-regionale' }],
};
const MEAN = TEMPLATES.find((item) => item.name === 'average-per-group-s3' && item.version === '1.0.0')!;

export function socialCases(): SocialCase[] {
  const project = `resource_type=project&resource_id=${MOCK_PROJECT_ID}`;
  const meanValues = toTemplateValues(MEAN.parameters, templateDefaults(MEAN.name, MEAN.parameters));
  return [
    // --- panel social (#52) ------------------------------------------------------------------
    {
      name: 'S project timeline',
      method: 'GET',
      path: '/activities',
      query: `${project}&batch_size=20`,
      status: 200,
    },
    {
      name: 'S timeline, page next (X-Cursor)',
      method: 'GET',
      path: '/activities',
      query: `${project}&batch_size=5`,
      headers: { 'X-Cursor': 'act-0005' },
      status: 200,
    },
    {
      name: 'S timeline d’un job',
      method: 'GET',
      path: '/activities',
      query: `resource_type=job&resource_id=${MOCK_JOB_ID}`,
      status: 200,
    },
    {
      name: 'S summary of contributions',
      method: 'GET',
      path: `/activities/${MOCK_PROJECT_ID}/summary`,
      query: 'resource_type=project',
      status: 200,
    },
    {
      name: 'S reactions to an activity',
      method: 'GET',
      path: '/activities/act-0001/reactions',
      status: 200,
    },
    {
      name: 'S react',
      method: 'POST',
      path: '/activities/act-0002/reactions',
      body: { id: 'like' },
      contentType: JSON_TYPE,
      status: 201,
    },
    {
      name: 'S remove one’s reaction',
      method: 'DELETE',
      path: '/activities/act-0003/reactions/like',
      status: 204,
    },
    { name: 'S comments', method: 'GET', path: '/activities/act-0001/comments', status: 200 },
    {
      name: 'S commenter',
      method: 'POST',
      path: '/activities/act-0001/comments',
      body: { comment: 'Vu, merci.' },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'S edit one’s comment',
      method: 'PUT',
      path: '/activities/act-0001/comments/cmt-0002',
      body: { comment: 'Thanks: partitioning did the job.' },
      contentType: JSON_TYPE,
      status: 201,
    },
    {
      name: 'S edit someone else’s comment',
      method: 'PUT',
      path: '/activities/act-0001/comments/cmt-0001',
      body: { comment: 'Not mine.' },
      contentType: JSON_TYPE,
      status: 403,
    },
    {
      name: 'S delete one’s comment',
      method: 'DELETE',
      path: '/activities/act-0001/comments/cmt-0002',
      status: 204,
    },
    {
      name: 'S fil personnel',
      method: 'GET',
      path: '/activities',
      query: 'resource_type=user&resource_id=usr_camille',
      status: 200,
    },
    {
      name: 'S subscriptions of a user',
      method: 'GET',
      path: '/users/usr_camille/following',
      status: 200,
    },
    {
      name: 'S project followers',
      method: 'GET',
      path: `/projects/${MOCK_PROJECT_ID}/followers`,
      status: 200,
    },
    { name: 'S followers of a job', method: 'GET', path: `/jobs/${MOCK_JOB_ID}/followers`, status: 200 },
    {
      name: 'S followers of a workflow',
      method: 'GET',
      path: `/workflows/${MOCK_WORKFLOW_ID}/followers`,
      status: 200,
    },
    // Camille already follows their project: replaying returns 200 and the existing subscription.
    {
      name: 'S follow the project (already followed)',
      method: 'POST',
      path: `/projects/${MOCK_PROJECT_ID}/followers`,
      status: 200,
    },
    { name: 'S follow a job', method: 'POST', path: `/jobs/${MOCK_JOB_ID}/followers`, status: 201 },
    {
      name: 'S follow a workflow',
      method: 'POST',
      path: `/workflows/${MOCK_WORKFLOW_ID}/followers`,
      status: 201,
    },
    {
      name: 'S unfollow the project',
      method: 'DELETE',
      path: `/following/projects/${MOCK_PROJECT_ID}`,
      status: 204,
    },
    {
      name: 'S unfollow a job',
      method: 'DELETE',
      path: `/following/jobs/${MOCK_JOB_ID}`,
      status: 404,
    },
    {
      name: 'S unfollow a workflow',
      method: 'DELETE',
      path: `/following/workflows/${MOCK_WORKFLOW_ID}`,
      status: 404,
    },
    // --- workspaces (#55) --------------------------------------------------------------------
    {
      name: 'W create a workspace attached to a project',
      method: 'POST',
      path: '/workspaces',
      body: toWorkspacePayload({
        ...workspaceDefaults('vscode', CATALOGS, MOCK_PROJECT_ID),
        name: 'vscode-project',
      }),
      contentType: vnd('workspace'),
      status: 201,
    },
    {
      name: 'W attach a free workspace',
      method: 'PATCH',
      path: '/workspaces/wks-vscode-pipelines',
      body: toJsonPatch(
        { name: 'vscode-pipelines' },
        toWorkspaceEditPayload(
          { name: 'vscode-pipelines' },
          { ...workspaceEditValues({ name: 'vscode-pipelines' }), project: MOCK_PROJECT_ID },
        ),
      ),
      contentType: 'application/json-patch+json',
      status: 200,
    },
    {
      name: 'W start a workspace',
      method: 'POST',
      path: '/workspaces/wks-vscode-pipelines/start',
      status: 202,
    },
    { name: 'W stop a workspace', method: 'POST', path: '/workspaces/wks-jupyter-conso/stop', status: 202 },
    {
      name: 'W start an unknown workspace',
      method: 'POST',
      path: '/workspaces/wks-unknown/start',
      status: 404,
    },
    {
      name: 'W stop an unknown workspace',
      method: 'POST',
      path: '/workspaces/wks-unknown/stop',
      status: 404,
    },
    // --- gallery of low-code templates and actions (#54) --------------------------------------
    { name: 'G templates', method: 'GET', path: '/templates', status: 200 },
    {
      name: 'G versions of a template',
      method: 'GET',
      path: `/templates/${MEAN.name}/versions`,
      status: 200,
    },
    {
      name: 'G metadata of a version',
      method: 'GET',
      path: `/templates/${MEAN.name}/versions/1.0.0`,
      status: 200,
    },
    {
      name: 'G render a template',
      method: 'POST',
      path: `/renders/${MEAN.name}/versions/1.0.0`,
      body: meanValues,
      contentType: JSON_TYPE,
      status: 201,
    },
    { name: 'G actions on a DAG', method: 'GET', path: '/tasks/actions', status: 200 },
    {
      name: 'G check the DAG of a template',
      method: 'POST',
      path: '/tasks/actions',
      body: {
        type: 'verify',
        language: 'pyspark',
        dag: (renderTemplate(MEAN, meanValues) as { dag: unknown }).dag,
      },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'G check a DAG',
      method: 'POST',
      path: '/tasks/actions',
      body: { type: 'verify', language: 'pyspark', dag: { id: 'x', tasks: [] } },
      contentType: JSON_TYPE,
      status: 400,
    },
  ];
}

/**
 * Deviations OF THE CONTRACT on these panels (the mock follows the backend). The eight reported by the console
 * were closed in the contract on 2026-10-06 (`fix/contrat-social-lowcode`, additions only): `Follow.resource`
 * covers the nine followed types (`FollowedResource`), the 404 of the social panel is declared, the templates
 * declare their body (`LowCodeTemplateMetadata`, `DagUnverified`), and `applyTask` declares
 * `application/json` (report) and `application/zip` (archive) as 200, the `Error` as 400.
 */
export const SOCIAL_CONTRACT_DEFECTS: Record<string, { proof: string; symptom: string }> = {};
