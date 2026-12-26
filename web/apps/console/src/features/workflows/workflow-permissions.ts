// SPDX-License-Identifier: Apache-2.0
/**
 * What `WorkflowManager` asks, so that the screens ask the same and nothing more.
 */
import type { PermissionRule } from '@/components/patterns';

/** Editing, launching, deleting a workflow: held on the workflow or on its project. */
export const workflowRule = (permission: string, workflowId: string, projectId: string): PermissionRule => ({
  permission,
  resource: { type: 'workflow', id: workflowId },
  or: { permission, resource: { type: 'project', id: projectId } },
});

/** Deleting a run: `/workflow/edit` on the workflow, or `/run/delete` on the project. */
export const workflowRunDeleteRule = (workflowId: string, projectId: string): PermissionRule => ({
  permission: '/workflow/edit',
  resource: { type: 'workflow', id: workflowId },
  or: { permission: '/run/delete', resource: { type: 'project', id: projectId } },
});

/** Creating: `/workflow/create` on the organisation AND `/project/edit` on the project. */
export const workflowCreateRule = (tenantId: string, projectId: string): PermissionRule => ({
  permission: '/workflow/create',
  resource: { type: 'tenant', id: tenantId },
  and: { permission: '/project/edit', resource: { type: 'project', id: projectId } },
});
