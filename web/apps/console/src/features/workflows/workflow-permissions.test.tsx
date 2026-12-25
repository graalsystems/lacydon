// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { screen } from '@testing-library/react';
import { Can, PermissionsProvider, type PermissionRule } from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { jobCreateRule } from '@/features/jobs/job-permissions';
import { createTestQueryClient, renderWithProviders, seedPermissions } from '@/test/render';
import { workflowCreateRule, workflowRule, workflowRunDeleteRule } from './workflow-permissions';

const RESOURCES: Record<string, string> = { tenant: 't1', project: 'prj_1', workflow: 'wf_1' };

/** Renders one action for somebody who holds `held`, resource type by resource type. */
function enabled(rule: PermissionRule, held: Record<string, string[]>): boolean {
  const client = createTestQueryClient();
  for (const [type, id] of Object.entries(RESOURCES)) {
    seedPermissions(client, { tenantId: 't1', resource: { type, id }, granted: held[type] ?? [] });
  }
  const { unmount } = renderWithProviders(
    <PermissionsProvider tenantId="t1">
      <Can {...rule} mode="disable">
        <Button>act</Button>
      </Can>
    </PermissionsProvider>,
    { client },
  );
  const result = !(screen.getByRole('button', { name: 'act' }) as HTMLButtonElement).disabled;
  unmount();
  return result;
}

describe('the rules of the workflow and job screens are those of the managers', () => {
  it('edits and launches a workflow with the permission held on it or on its project', () => {
    const edit = workflowRule('/workflow/edit', 'wf_1', 'prj_1');
    expect(enabled(edit, { workflow: ['/workflow/edit'] })).toBe(true);
    expect(enabled(edit, { project: ['/workflow/edit'] })).toBe(true);
    expect(enabled(edit, { project: ['/workflow/read'] })).toBe(false);
  });

  it('creates a workflow with /workflow/create on the organisation and /project/edit on the project', () => {
    const create = workflowCreateRule('t1', 'prj_1');
    expect(enabled(create, { tenant: ['/workflow/create'], project: ['/project/edit'] })).toBe(true);
    expect(enabled(create, { tenant: ['/workflow/create'] })).toBe(false);
    expect(enabled(create, { project: ['/project/edit', '/workflow/create'] })).toBe(false);
  });

  it('deletes a run with /workflow/edit on the workflow or /run/delete on the project', () => {
    const remove = workflowRunDeleteRule('wf_1', 'prj_1');
    expect(enabled(remove, { workflow: ['/workflow/edit'] })).toBe(true);
    expect(enabled(remove, { project: ['/run/delete'] })).toBe(true);
    expect(enabled(remove, { project: ['/workflow/edit'] })).toBe(false);
  });

  it('creates a job with /project/edit: a reader of the project does not', () => {
    expect(enabled(jobCreateRule('prj_1'), { project: ['/project/edit'] })).toBe(true);
    expect(enabled(jobCreateRule('prj_1'), { project: ['/project/read'] })).toBe(false);
  });
});
