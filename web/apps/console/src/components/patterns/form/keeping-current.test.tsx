// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { secretEditSchema } from '@/features/access/access-forms';
import { infrastructureSchema } from '@/features/admin/infrastructures/infrastructure-forms';
import { streamEditSchema } from '@/features/admin/streams/stream-forms';
import { workspaceEditSchema } from '@/features/admin/workspaces/workspace-forms';
import { connectionSchema } from '@/features/data/connections/connection-forms';
import { identityIssues } from '@/features/data/kerberos-identities/identity-model';
import { definitionSchema as jobSchema } from '@/features/jobs/job-definition-schema';
import { projectSettingsSchema } from '@/features/projects/project-settings';
import { definitionSchema as workflowSchema } from '@/features/workflows/workflow-definition-schema';
import { validateDefinition } from '@/features/workflows/graph/workflow-graph';
import i18n from '@/i18n';

const t = i18n.t.bind(i18n);
const NAME = 'Entrepôt du commerce';

/** Does this schema refuse the NAME field? Other fields are not the point here. */
const refusesName = (
  schema: {
    safeParse: (value: unknown) => { success: boolean; error?: { issues: { path: PropertyKey[] }[] } };
  },
  name: string,
) => schema.safeParse({ name }).error?.issues.some((issue) => issue.path[0] === 'name') ?? false;

const EDIT_FORMS = {
  job: (current?: string) => jobSchema(current),
  workflow: (current?: string) => workflowSchema(current),
  project: (current?: string) => projectSettingsSchema(current),
  secret: (current?: string) => secretEditSchema(current),
  workspace: (current?: string) => workspaceEditSchema(t, current),
  stream: (current?: string) => streamEditSchema(t, current),
  infrastructure: (current?: string) => infrastructureSchema(t, [], { currentName: current }),
  connection: (current?: string) => connectionSchema(t, { kinds: [] } as never, 'edit', current),
};

describe('an edit form accepts the name already there', () => {
  it.each(Object.entries(EDIT_FORMS))('%s: unchanged is accepted, changed follows the rule', (_, schema) => {
    expect(refusesName(schema(NAME), NAME)).toBe(false);
    expect(refusesName(schema(NAME), `${NAME} 2`)).toBe(true);
    expect(refusesName(schema(), NAME)).toBe(true);
  });

  it('still judges the rest of the form when the name is the saved one', () => {
    const verdict = jobSchema(NAME).safeParse({
      name: NAME,
      timeoutSeconds: 60,
      maxRetries: 0,
      scheduleType: 'cron',
      cronExpression: 'no',
    });
    expect(verdict.error?.issues.map((issue) => issue.path[0])).toContain('cronExpression');
  });

  it('kerberos identity', () => {
    const issues = (name: string, currentName?: string) =>
      identityIssues('keytab', { name }, { realms: [], secrets: [], currentName }).filter(
        (issue) => issue.path === 'name',
      );
    expect(issues(NAME, NAME)).toEqual([]);
    expect(issues(`${NAME} 2`, NAME)).toHaveLength(1);
  });

  it('workflow editor', () => {
    const codes = (name: string, saved?: string) =>
      validateDefinition({ name, tasks: [] }, saved).map((problem) => problem.code);
    expect(codes(NAME, NAME)).not.toContain('workflowNameInvalid');
    expect(codes(`${NAME} 2`, NAME)).toContain('workflowNameInvalid');
  });
});
