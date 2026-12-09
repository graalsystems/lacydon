// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import { MEDIA } from '../api/media.ts';
import { recipientsFor } from '../notify.ts';
import { assertProjectAllowed, defineTool, type ToolContext } from './types.ts';
import { id, notification, NOTIFY_OPERATIONS, pick } from './shared.ts';

/**
 * Écritures ajoutées le 2026-10-06 (ADR 0033, qui amende l'ADR 0022) : démarrer et arrêter un
 * espace de travail (`startWorkspace` / `stopWorkspace`, servis depuis la dette 58 du backend),
 * commenter une activité et suivre une ressource (volet social, #52).
 *
 * Même chaîne que toute écriture : garde de projet avant le réseau quand la ressource nomme son
 * projet, notification « Agent » après le succès (`actor_kind: agent`), et le résultat dit si elle
 * est partie. Aucune n'est destructive : un espace arrêté garde ses fichiers et se redémarre
 * (`start_workspace`), un commentaire et un abonnement n'effacent rien.
 */

type WorkspaceLike = { id?: string; name?: string; type?: string; status?: string; project_id?: string };

/** Lit l'espace (garde de projet), demande la bascule, notifie : `start` et `stop` ne diffèrent que du sens. */
async function toggleWorkspace(context: ToolContext, workspaceId: string, action: 'start' | 'stop') {
  const path = `/workspaces/${encodeURIComponent(workspaceId)}`;
  const { data: before } = await context.api.call<WorkspaceLike>({
    method: 'GET',
    path,
    accept: MEDIA.workspace,
  });
  if (before?.project_id) assertProjectAllowed(context.tenant, before.project_id);
  // 202 : la plateforme remet l'espace à une réplique (start) ou à zéro (stop) ; l'état se lit ensuite.
  await context.api.call<unknown>({ method: 'POST', path: `${path}/${action}`, accept: '*/*' });
  const name = before?.name ?? workspaceId;
  const notified = await context.notify({
    icon: action === 'start' ? 'play' : 'pause',
    subject: `Espace de travail ${action === 'start' ? 'démarré' : 'arrêté'} : ${name}`,
    body:
      action === 'start'
        ? `Un agent MCP a démarré l'espace de travail « ${name} ».`
        : `Un agent MCP a arrêté l'espace de travail « ${name} » ; ses fichiers sont gardés.`,
    vars: { action: `${action}_workspace`, workspace_id: workspaceId, type: before?.type ?? '' },
    to: await recipientsFor(context.api, before?.project_id),
  });
  return {
    workspace: pick(before, ['id', 'name', 'type', 'project_id']),
    workspace_id: workspaceId,
    accepted: true,
    previous_status: before?.status ?? null,
    ...notification(notified),
    next: 'get_workspace to follow its status.',
  };
}

const WORKSPACE_OPERATIONS = (action: 'start' | 'stop') =>
  [
    {
      method: 'GET',
      path: '/workspaces/{workspaceId}',
      operationId: 'findWorkspaceById',
      when: 'lecture avant bascule (garde de projet)',
    },
    {
      method: 'POST',
      path: `/workspaces/{workspaceId}/${action}`,
      operationId: action === 'start' ? 'startWorkspace' : 'stopWorkspace',
    },
    ...NOTIFY_OPERATIONS,
  ] as const;

export const startWorkspace = defineTool({
  name: 'start_workspace',
  title: 'Start a stopped workspace',
  description:
    'Start a stopped workspace again (one replica): its files are where they were left. Asynchronous — ' +
    'follow its status and URL with `get_workspace`. Requires /workspace/edit on the workspace (or /project/edit ' +
    'on its project).',
  readOnly: false,
  idempotent: true,
  inputShape: { workspace_id: id('Workspace id (see `list_workspaces`).') },
  operations: [...WORKSPACE_OPERATIONS('start')],
  run: (context, args) => toggleWorkspace(context, args.workspace_id, 'start'),
});

export const stopWorkspace = defineTool({
  name: 'stop_workspace',
  title: 'Stop a workspace (files kept)',
  description:
    'Stop a workspace (zero replica) to free its resources. Its files are KEPT and `start_workspace` brings it ' +
    'back: nothing is deleted (deleting is `delete_workspace`). Asynchronous — follow it with `get_workspace`. ' +
    'Requires /workspace/edit on the workspace (or /project/edit on its project).',
  readOnly: false,
  idempotent: true,
  inputShape: { workspace_id: id('Workspace id (see `list_workspaces`).') },
  operations: [...WORKSPACE_OPERATIONS('stop')],
  run: (context, args) => toggleWorkspace(context, args.workspace_id, 'stop'),
});

export const commentActivity = defineTool({
  name: 'comment_activity',
  title: 'Comment an activity',
  description:
    'Add a comment to one activity of a timeline (find it with `list_activity` kind "project"). The comment is ' +
    'signed by the identity of the agent and visible to whoever reads the resource. Returns the comments of ' +
    'the activity, the new one included.',
  readOnly: false,
  inputShape: {
    activity_id: id('Activity id (from `list_activity`).'),
    comment: z.string().min(1).max(2000).describe('Comment text (plain text, 2000 characters max).'),
  },
  operations: [
    {
      method: 'POST',
      path: '/activities/{activity_id}/comments',
      operationId: 'create_comment_for_activity',
    },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    const comment = args.comment.trim();
    if (!comment) throw new TypeError('`comment` must not be blank.');
    const { data } = await context.api.call<unknown>({
      method: 'POST',
      path: `/activities/${encodeURIComponent(args.activity_id)}/comments`,
      contentType: 'application/json',
      accept: 'application/json',
      body: { comment },
    });
    const comments = Array.isArray(data) ? data : [];
    const notified = await context.notify({
      icon: 'message-square',
      subject: 'Commentaire ajouté par un agent',
      body: `Un agent MCP a commenté l'activité ${args.activity_id} : « ${comment.slice(0, 200)} ».`,
      vars: { action: 'comment_activity', activity_id: args.activity_id },
      to: await recipientsFor(context.api, undefined),
    });
    return {
      activity_id: args.activity_id,
      total: comments.length,
      comments,
      ...notification(notified),
    };
  },
});

/** Les types qu'on peut suivre, et leur segment de chemin (`SocialRestApiConfig.FOLLOWABLE`). */
const FOLLOWABLE = {
  project: { segment: 'projects', operationId: 'create_project_follower' },
  job: { segment: 'jobs', operationId: 'create_job_follower' },
  workflow: { segment: 'workflows', operationId: 'create_workflow_follower' },
  experiment: { segment: 'experiments', operationId: 'create_experiment_follower' },
  endpoint: { segment: 'endpoints', operationId: 'create_endpoint_follower' },
  catalog: { segment: 'catalogs', operationId: 'create_catalog_follower' },
  database: { segment: 'databases', operationId: 'create_database_follower' },
  table: { segment: 'tables', operationId: 'create_table_follower' },
  user: { segment: 'users', operationId: 'create_user_follower' },
} as const;

type Followable = keyof typeof FOLLOWABLE;

export const followResource = defineTool({
  name: 'follow_resource',
  title: 'Follow a resource',
  description:
    'Subscribe the identity of the agent to a resource (project, job, workflow, experiment, endpoint, catalog ' +
    'layer, database, table or user): its activity then appears in the timeline of whoever follows it. ' +
    'Idempotent: following twice keeps one subscription. Allowed on what the agent can read.',
  readOnly: false,
  idempotent: true,
  inputShape: {
    resource_type: z
      .enum(Object.keys(FOLLOWABLE) as [Followable, ...Followable[]])
      .describe('Type of the resource.'),
    resource_id: id('Resource id.'),
  },
  operations: [
    ...Object.values(FOLLOWABLE).map((item) => ({
      method: 'POST' as const,
      path: `/${item.segment}/{${item.segment.replace(/s$/, '')}_id}/followers`,
      operationId: item.operationId,
      when: `resource_type ${item.segment.replace(/s$/, '')}`,
    })),
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    if (args.resource_type === 'project') assertProjectAllowed(context.tenant, args.resource_id);
    const { segment } = FOLLOWABLE[args.resource_type];
    const { data, response } = await context.api.call<unknown>({
      method: 'POST',
      path: `/${segment}/${encodeURIComponent(args.resource_id)}/followers`,
      accept: 'application/json',
    });
    const created = response.status === 201;
    const notified = await context.notify({
      icon: 'bell',
      subject: `Ressource suivie par un agent : ${args.resource_type} ${args.resource_id}`,
      body: `Un agent MCP suit désormais ${args.resource_type} ${args.resource_id}.`,
      vars: { action: 'follow_resource', resource_type: args.resource_type, resource_id: args.resource_id },
      to: await recipientsFor(context.api, args.resource_type === 'project' ? args.resource_id : undefined),
    });
    return {
      resource_type: args.resource_type,
      resource_id: args.resource_id,
      following: true,
      already_following: !created,
      follow: pick(data, ['id']),
      ...notification(notified),
    };
  },
});

export const socialWriteTools = [startWorkspace, stopWorkspace, commentActivity, followResource];
