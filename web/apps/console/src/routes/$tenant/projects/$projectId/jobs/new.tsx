// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { JobWizardPage, type JobWizardPrefill } from '@/features/jobs/job-wizard';
import { isJobType } from '@/features/jobs/types';
import { ConsoleShell } from '@/features/shell/console-shell';

/**
 * New job — `new/job` in legacy. The prefill lives in the URL: `?type=lowcode&graph=…`
 * from the editor's "Create a job" button, `?from=<job>` from "Duplicate".
 */
export const Route = createFileRoute('/$tenant/projects/$projectId/jobs/new')({
  validateSearch: (search: Record<string, unknown>): JobWizardPrefill => ({
    ...(isJobType(search['type']) ? { type: search['type'] } : {}),
    ...(typeof search['graph'] === 'string' && search['graph'] ? { graph: search['graph'] } : {}),
    ...(typeof search['from'] === 'string' && search['from'] ? { from: search['from'] } : {}),
  }),
  component: NewJobRoute,
});

function NewJobRoute() {
  const { tenant, projectId } = Route.useParams();
  const prefill = Route.useSearch();
  const { t } = useTranslation();
  return (
    <ConsoleShell
      tenantId={tenant}
      projectId={projectId}
      activeItem="jobs"
      crumbs={[{ label: t('nav.items.jobs') }, { label: t('jobs.wizard.title') }]}
    >
      {/* `key`: another prefill (another graph, another copied job) starts from a fresh wizard. */}
      <JobWizardPage
        key={`${prefill.type ?? ''}|${prefill.graph ?? ''}|${prefill.from ?? ''}`}
        tenantId={tenant}
        projectId={projectId}
        prefill={prefill}
      />
    </ConsoleShell>
  );
}
