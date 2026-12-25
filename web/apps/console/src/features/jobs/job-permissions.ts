// SPDX-License-Identifier: Apache-2.0
import type { PermissionRule } from '@/components/patterns';

/** Creating a job writes into the project, like creating a workflow or importing. */
export const jobCreateRule = (projectId: string): PermissionRule => ({
  permission: '/project/edit',
  resource: { type: 'project', id: projectId },
});
