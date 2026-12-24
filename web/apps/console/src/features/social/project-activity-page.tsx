// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import { LayoutDashboardIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { projectQuery } from '@/api/queries';
import { Can, classifyError, errorDetail, PageHeader, ResourceState } from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { Skeleton } from '@/components/ui/skeleton';
import { formatNumber } from '@/lib/format';
import { ActivityFeed } from './activity-feed';
import { FollowButton } from './follow-button';
import { timelineSummaryQuery } from './social-api';

/**
 * Activity of a project (#52) — the feed of what happened in the project and its resources (jobs,
 * workflows, experiments, endpoints: a resource's timeline includes that of which it is the
 * parent), with reactions and comments, the contribution summary
 * (`GET /activities/{id}/summary`) and the "Follow" button.
 *
 * Reverses a choice of the wave 1 port ("Follow / timeline widgets: social timeline
 * removed"): the social panel has been served by graal-api since 2026-10-06. Panel disabled
 * (`system.jdbc-timeline`, 501): the screen says so, "feature unavailable", without red.
 */
export function ProjectActivityPage({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  return (
    <Can permission="/project/read" resource={{ type: 'project', id: projectId }}>
      {(verdict) =>
        verdict.pending ? (
          <ResourceState kind="loading" rows={4} />
        ) : verdict.allowed ? (
          <ProjectActivity tenantId={tenantId} projectId={projectId} />
        ) : (
          <ResourceState kind="forbidden" />
        )
      }
    </Can>
  );
}

function ProjectActivity({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t } = useTranslation();
  const project = useQuery(projectQuery(tenantId, projectId));
  if (project.isPending) return <ResourceState kind="loading" rows={4} />;
  if (project.error)
    return (
      <ResourceState
        kind={classifyError(project.error)}
        detail={errorDetail(project.error)}
        error={project.error}
      />
    );
  if (!project.data?.id) return <ResourceState kind="not-found" />;
  const name = project.data.name ?? projectId;
  const overviewHref: string = `/${tenantId}/projects/${projectId}`;
  return (
    <div className="mx-auto max-w-4xl space-y-5 px-6 py-5" data-testid="project-activity">
      <PageHeader
        title={t('social.page.title')}
        description={t('social.page.subtitle', { project: name })}
        actions={
          <>
            <Button variant="ghost" asChild>
              <Link to={overviewHref} data-testid="project-activity-overview">
                <LayoutDashboardIcon />
                {t('overview.title')}
              </Link>
            </Button>
            <FollowButton tenantId={tenantId} type="project" id={projectId} name={name} />
          </>
        }
      />
      <Summary tenantId={tenantId} projectId={projectId} />
      <ActivityFeed tenantId={tenantId} type="project" id={projectId} testId="project-feed" />
    </div>
  );
}

/** Contributions of the project: total, active days, since when. Disabled (501): nothing, the feed says so. */
function Summary({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t, i18n } = useTranslation();
  const summary = useQuery(timelineSummaryQuery(tenantId, 'project', projectId, undefined));
  if (summary.isPending)
    return (
      <div className="grid gap-3 sm:grid-cols-3">
        {Array.from({ length: 3 }, (_, index) => (
          <Skeleton key={index} className="h-[76px] rounded-xl" />
        ))}
      </div>
    );
  const data = summary.data;
  if (summary.error || !data) return null;
  const days = data.timeline_summary.filter((day) => day.count > 0).length;
  const since = data.min_date ? new Date(`${data.min_date}T00:00:00`) : undefined;
  const tiles = [
    { label: t('social.summary.contributions'), value: formatNumber(data.sum_contributions, i18n.language) },
    { label: t('social.summary.activeDays'), value: formatNumber(days, i18n.language) },
    {
      label: t('social.summary.since'),
      value:
        since && !Number.isNaN(since.getTime())
          ? new Intl.DateTimeFormat(i18n.language, { dateStyle: 'medium' }).format(since)
          : '—',
    },
  ];
  return (
    <div className="grid gap-3 sm:grid-cols-3" data-testid="project-activity-summary">
      {tiles.map((tile) => (
        <div key={tile.label} className="rounded-lg border bg-surface-1 px-4 py-3">
          <div className="text-caption text-muted-foreground uppercase">{tile.label}</div>
          <div className="mt-1 font-mono text-xl font-medium text-foreground tabular-nums">{tile.value}</div>
        </div>
      ))}
    </div>
  );
}
