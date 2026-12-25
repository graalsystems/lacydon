// SPDX-License-Identifier: Apache-2.0
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { createRun, toUiJob, type ContractRun } from '@/api/contract';
import { jobsQuery, projectQuery, projectRunsQuery, queryKeys } from '@/api/queries';
import { Skeleton } from '@/components/ui/skeleton';
import { useRunLauncher } from '@/features/runs/run-launcher';
import { JobsTable } from './jobs-table';
import { jobCreateRule } from './job-permissions';

/**
 * List of the project's jobs. The last run of each job comes from
 * `GET /projects/{id}/runs`: the contract does not expose the status in `Job`, it is the most
 * recent run that carries it.
 */
export function JobsPage({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const project = useQuery(projectQuery(tenantId, projectId));
  const jobs = useQuery(jobsQuery(tenantId, projectId));
  const runs = useQuery(projectRunsQuery(tenantId, projectId));

  const lastRunByJob = new Map<string, ContractRun>();
  for (const run of runs.data ?? []) {
    const jobId = run.job_id ?? '';
    if (!lastRunByJob.has(jobId)) lastRunByJob.set(jobId, run);
  }

  const launcher = useRunLauncher<ContractRun>({
    tenantId,
    failureMessage: t('jobs.runFailed'),
    onLaunched: async (created) => {
      toast.success(t('jobs.runStarted', { name: created.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: queryKeys.projectRuns(tenantId, projectId) });
      if (created.job_id && created.id) {
        await navigate({
          to: `/${tenantId}/projects/${projectId}/jobs/${created.job_id}/runs/${created.id}`,
        });
      }
    },
  });

  if (jobs.isPending) {
    return (
      <div className="space-y-3 px-6 py-5" data-testid="jobs-loading">
        <Skeleton className="h-8 w-64" />
        <Skeleton className="h-96 rounded-xl" />
      </div>
    );
  }

  const items = (jobs.data?.items ?? []).map((job) => toUiJob(job, lastRunByJob.get(job.id ?? '')));

  return (
    <div className="px-6 py-5">
      <JobsTable
        tenantId={tenantId}
        jobs={items}
        total={jobs.data?.total ?? items.length}
        project={project.data?.name}
        now={new Date()}
        runHrefFor={(job) => {
          const last = lastRunByJob.get(job.id);
          return last?.id ? `/${tenantId}/projects/${projectId}/jobs/${job.id}/runs/${last.id}` : undefined;
        }}
        jobHrefFor={(job) => `/${tenantId}/projects/${projectId}/jobs/${job.id}`}
        newJobHref={`/${tenantId}/projects/${projectId}/jobs/new`}
        createRule={jobCreateRule(projectId)}
        duplicateHrefFor={(job) => ({
          to: `/${tenantId}/projects/${projectId}/jobs/new`,
          search: { from: job.id },
        })}
        onRefresh={() =>
          void Promise.all([
            queryClient.invalidateQueries({ queryKey: queryKeys.projectRuns(tenantId, projectId) }),
            queryClient.invalidateQueries({ queryKey: [tenantId, 'project', projectId, 'jobs'] }),
          ])
        }
        onRunNow={(job) =>
          void launcher.start((infrastructureId) =>
            createRun(job.id, { infrastructure_id: infrastructureId }),
          )
        }
      />
      {launcher.dialog}
    </div>
  );
}
