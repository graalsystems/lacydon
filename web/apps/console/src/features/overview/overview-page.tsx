// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import {
  ActivityIcon,
  GaugeIcon,
  ListChecksIcon,
  PlayIcon,
  PlusIcon,
  SettingsIcon,
  UsersIcon,
} from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { asRunStatus, toUiJob, type ContractRun } from '@/api/contract';
import { jobsQuery, projectQuery, projectRunsQuery, projectStatsQuery } from '@/api/queries';
import {
  AgentBadge,
  asPage,
  Can,
  classifyError,
  errorDetail,
  PageHeader,
  ResourceListPage,
  ResourceState,
  RUN_STATUSES,
  StatusBadge,
  type ListColumn,
  type ListFilter,
} from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { Skeleton } from '@/components/ui/skeleton';
import { FollowButton } from '@/features/social/follow-button';
import { formatDuration, formatNumber, formatRelative } from '@/lib/format';
import { cn } from '@/lib/utils';
import { ProjectContents } from './project-contents-view';

/**
 * Vue d'ensemble d'un projet — brief `docs/porting/vague-1/projet-vue-ensemble.md`
 * (legacy `project/details/project-details.component.ts`, **acte 2 de la démo**).
 *
 * Ce que le portage garde du legacy : les compteurs de runs (`GET /projects/{id}/stats`) et
 * l'activité récente (`GET /projects/{id}/runs`), plus les accès rapides jobs/workflows.
 *
 * Depuis le 2026-10-06 (volet social, #52) : « Suivre » le projet dans l'en-tête, et « Activité »
 * mène au fil du projet (`/$tenant/projects/$projectId/activity`, réactions et commentaires).
 *
 * Depuis le 2026-11-06 (retour de Vincent : « très vide ») : le **contenu du projet**, une section par
 * sorte de charge configurée, avec compteur et « Voir tout » (`project-contents-view.tsx`).
 *
 * Ce qu'il ne porte PAS, et pourquoi :
 *   - indicateurs **devices/edge** et **infrastructure cloud** (`DeviceService`,
 *     `InfrastructureService`) : les deux aires sortent du périmètre v1 (README §2.2, #61-63),
 *     donc pas de jauge de capacité (`findCapacityByInfrastructureById`) ;
 *   - le résumé **coûts** reste sur l'écran Coûts dédié (vague 3) : `GET /costs` répond 501
 *     `feature_disabled`, l'afficher ici mettrait « fonction indisponible » sur l'écran d'arrivée ;
 *   - les **courbes ngx-echarts** : chantier de dataviz à part, signalé dans le rapport.
 *
 * Tous les états (chargement, vide, erreur, sans droits) viennent des patterns : cet écran
 * n'écrit ni squelette de liste, ni message d'erreur, ni tableau.
 */
export function OverviewPage({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  return (
    <Can permission="/project/read" resource={{ type: 'project', id: projectId }}>
      {(verdict) =>
        verdict.pending ? (
          <ResourceState kind="loading" rows={4} />
        ) : verdict.allowed ? (
          <ProjectOverview tenantId={tenantId} projectId={projectId} />
        ) : (
          <ResourceState kind="forbidden" />
        )
      }
    </Can>
  );
}

function ProjectOverview({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t, i18n } = useTranslation();
  const now = new Date();
  const project = useQuery(projectQuery(tenantId, projectId));
  const stats = useQuery(projectStatsQuery(tenantId, projectId));
  const runs = useQuery(projectRunsQuery(tenantId, projectId));
  const jobs = useQuery(jobsQuery(tenantId, projectId));

  // Le projet porte l'écran : son échec est l'échec de l'écran (404 lisible, 403, 501, erreur).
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

  // `Link to` est typé sur l'arbre de routes : les cibles construites à l'exécution passent par
  // une chaîne, comme `rowHref` de `ResourceListPage`.
  const jobsHref: string = `/${tenantId}/projects/${projectId}/jobs`;
  // ADR 0102 : « Nouveau workflow » ouvre l'éditeur de graphe ; l'assistant pas à pas reste en action secondaire.
  const newWorkflowHref: string = `/${tenantId}/projects/${projectId}/workflows/editor`;
  const workflowWizardHref: string = `/${tenantId}/projects/${projectId}/workflows/new`;
  // Lot L4 : qui a accès au projet (affectations de rôles sur le projet).
  const membersHref: string = `/${tenantId}/projects/${projectId}/members`;
  const activityHref: string = `/${tenantId}/projects/${projectId}/activity`;
  // 2026-10-23 (écarts avec la console Angular) : métriques CPU/mémoire et réglages du projet.
  const metricsHref: string = `/${tenantId}/projects/${projectId}/metrics`;
  const settingsHref: string = `/${tenantId}/projects/${projectId}/settings`;
  const jobById = new Map((jobs.data?.items ?? []).map((job) => [job.id ?? '', job]));
  const jobNameOf = (run: ContractRun) => jobById.get(run.job_id ?? '')?.name ?? run.job_id ?? '—';

  const columns: ListColumn<ContractRun>[] = [
    {
      id: 'job',
      header: t('overview.columns.job'),
      sortValue: jobNameOf,
      cell: jobNameOf,
    },
    {
      id: 'run',
      header: t('overview.columns.run'),
      sortValue: (run) => Number(run.metadata?.['number'] ?? 0),
      cell: (run) => <span className="font-mono text-xs text-muted-foreground">{run.name ?? '—'}</span>,
    },
    {
      id: 'status',
      header: t('overview.columns.status'),
      sortValue: (run) => run.status ?? '',
      cell: (run) => <StatusBadge status={asRunStatus(run.status)} />,
    },
    {
      id: 'triggeredBy',
      header: t('overview.columns.triggeredBy'),
      sortValue: (run) => String(run.metadata?.['triggered_by'] ?? run.initiator ?? ''),
      cell: (run) => {
        const job = jobById.get(run.job_id ?? '');
        const owner = job ? toUiJob(job, run).owner : undefined;
        return (
          <span className="inline-flex items-center gap-1.5 text-muted-foreground">
            {owner?.kind === 'agent' && <AgentBadge client={owner.client} />}
            <span className="truncate">{owner?.name ?? run.initiator ?? '—'}</span>
          </span>
        );
      },
    },
    {
      id: 'started',
      header: t('overview.columns.started'),
      align: 'end',
      className: 'whitespace-nowrap',
      headClassName: 'whitespace-nowrap',
      sortValue: (run) => run.created ?? '',
      cell: (run) => (
        <span className="text-muted-foreground">
          {run.created ? formatRelative(new Date(run.created), now, i18n.language) : '—'}
        </span>
      ),
    },
    {
      id: 'duration',
      header: t('overview.columns.duration'),
      align: 'end',
      sortValue: (run) => Number(run.metadata?.['duration_seconds'] ?? 0),
      cell: (run) => {
        const seconds = run.metadata?.['duration_seconds'];
        return (
          <span className="font-mono text-xs text-muted-foreground tabular-nums">
            {typeof seconds === 'number' ? formatDuration(seconds, i18n.language) : '—'}
          </span>
        );
      },
    },
  ];

  // Aucune opération paginée du contrat n'accepte de filtre serveur : le filtre du pattern
  // travaille en mémoire, sur la page courante (cf. `patterns/CLAUDE.md` §5).
  const filters: ListFilter<ContractRun>[] = [
    {
      id: 'status',
      label: t('overview.columns.status'),
      options: RUN_STATUSES.map((status) => ({ value: status, label: t(`status.${status}`) })),
      match: (run, value) => asRunStatus(run.status) === value,
    },
  ];

  return (
    // La page défile d'un bloc : en-tête, compteurs, contenu du projet, puis l'activité récente (8 lignes
    // par page, la liste du pattern prend sa hauteur de contenu).
    <div className="h-full min-h-0 overflow-auto" data-testid="project-overview">
      <div className="space-y-4 px-6 pt-5 pb-1">
        <PageHeader
          // Le titre reste « Vue d'ensemble » : le projet est nommé par le sélecteur de projet et
          // dans la description. `/$tenant/overview` redirige ici (dernier projet ouvert).
          title={t('overview.title')}
          description={
            project.data.name
              ? t('overview.subtitle', { project: project.data.name })
              : t('overview.subtitle', { context: 'unnamed' })
          }
          meta={
            project.data.description ? (
              // La description cède la place la première : le titre ne se tronque pas pour elle.
              <span className="min-w-0 shrink-[1000] truncate text-control text-muted-foreground">
                {project.data.description}
              </span>
            ) : undefined
          }
          // Sept actions : sous 1 280 px, les quatre liens de navigation du projet n'affichent que leur
          // icône (nom accessible et infobulle gardés) — sinon le titre se tronquait (« Vue d'ens… »).
          actions={
            <>
              <FollowButton
                tenantId={tenantId}
                type="project"
                id={projectId}
                name={project.data.name ?? projectId}
              />
              <Button variant="outline" asChild>
                <Link
                  to={activityHref}
                  data-testid="overview-activity"
                  aria-label={t('social.page.short')}
                  title={t('social.page.short')}
                >
                  <ActivityIcon />
                  <span className="hidden xl:inline">{t('social.page.short')}</span>
                </Link>
              </Button>
              <Button variant="outline" asChild>
                <Link
                  to={membersHref}
                  data-testid="overview-members"
                  aria-label={t('access.projectMembers.short')}
                  title={t('access.projectMembers.short')}
                >
                  <UsersIcon />
                  <span className="hidden xl:inline">{t('access.projectMembers.short')}</span>
                </Link>
              </Button>
              <Button variant="outline" asChild>
                <Link
                  to={metricsHref}
                  data-testid="overview-metrics"
                  aria-label={t('projectMetrics.short')}
                  title={t('projectMetrics.short')}
                >
                  <GaugeIcon />
                  <span className="hidden xl:inline">{t('projectMetrics.short')}</span>
                </Link>
              </Button>
              <Button variant="outline" asChild>
                <Link
                  to={settingsHref}
                  data-testid="overview-settings"
                  aria-label={t('projectSettings.short')}
                  title={t('projectSettings.short')}
                >
                  <SettingsIcon />
                  <span className="hidden xl:inline">{t('projectSettings.short')}</span>
                </Link>
              </Button>
              <Button variant="outline" asChild>
                <Link to={jobsHref}>
                  <PlayIcon />
                  {t('overview.viewJobs')}
                </Link>
              </Button>
              <Can permission="/workflow/create" resource={{ type: 'project', id: projectId }}>
                <Button variant="outline" asChild>
                  <Link
                    to={workflowWizardHref}
                    data-testid="overview-workflow-wizard"
                    aria-label={t('workflowEditor.openWizard')}
                    title={t('workflowEditor.openWizard')}
                  >
                    <ListChecksIcon />
                    <span className="hidden xl:inline">{t('workflowEditor.openWizard')}</span>
                  </Link>
                </Button>
              </Can>
              <Can permission="/workflow/create" resource={{ type: 'project', id: projectId }} mode="disable">
                <Button asChild data-testid="overview-new-workflow">
                  <Link to={newWorkflowHref}>
                    <PlusIcon />
                    {t('workflows.new')}
                  </Link>
                </Button>
              </Can>
            </>
          }
        />
        <Stats
          state={{ isPending: stats.isPending, error: stats.error }}
          values={stats.data}
          locale={i18n.language}
        />
        <ProjectContents tenantId={tenantId} projectId={projectId} />
      </div>

      {/* Bloc sans hauteur imposée : le `h-full` du pattern y vaut sa hauteur de contenu (8 lignes au plus). */}
      <div>
        <ResourceListPage<ContractRun>
          title={t('overview.recent')}
          state={{ isPending: runs.isPending, error: runs.error, data: asPage(runs.data) }}
          columns={columns}
          rowKey={(run) => run.id ?? ''}
          rowHref={(run) =>
            run.job_id && run.id
              ? `/${tenantId}/projects/${projectId}/jobs/${run.job_id}/runs/${run.id}`
              : undefined
          }
          search={{ placeholder: t('overview.searchPlaceholder'), text: jobNameOf }}
          filters={filters}
          defaultSort={{ columnId: 'started', direction: 'desc' }}
          pagination={{ mode: 'client', size: 8 }}
          empty={{ title: t('overview.empty'), description: t('overview.emptyHelp') }}
          testId="overview-runs"
        />
      </div>
    </div>
  );
}

/**
 * Tuiles chiffrées. Le pattern `ResourceState` couvre chargement et erreur ; la tuile elle-même
 * reste locale, comme la `StatCard` de l'écran de référence n°2 — une demande de pattern partagé
 * `StatTile` est remontée au propriétaire des patterns (rapport de portage). Ombre décalée teintée de
 * l'accent (`.card-offset`), comme les cartes de l'Agentic Platform et la carte de connexion (2026-12-17).
 */
function Stats({
  state,
  values,
  locale,
}: {
  state: { isPending: boolean; error?: unknown };
  values: { total?: number; running?: number; completed?: number; failed?: number } | undefined;
  locale: string;
}) {
  const { t } = useTranslation();
  if (state.error) return <ResourceState kind={classifyError(state.error)} className="py-6" />;
  if (state.isPending)
    return (
      <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-4">
        {Array.from({ length: 4 }, (_, index) => (
          <Skeleton key={index} className="card-offset h-[88px] rounded-xl" />
        ))}
      </div>
    );

  const tiles = [
    { label: t('overview.runsTotal'), value: values?.total ?? 0 },
    { label: t('overview.runsRunning'), value: values?.running ?? 0 },
    { label: t('overview.runsSucceeded'), value: values?.completed ?? 0, tone: 'success' as const },
    { label: t('overview.runsFailed'), value: values?.failed ?? 0, tone: 'danger' as const },
  ];

  return (
    <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-4">
      {tiles.map((tile) => (
        <div key={tile.label} className="card-offset rounded-lg border bg-surface-1 px-4 py-3">
          <div className="text-caption text-muted-foreground uppercase">{tile.label}</div>
          <div
            className={cn(
              'mt-1 font-mono text-2xl font-medium tabular-nums',
              tile.tone === 'danger'
                ? 'text-danger-text'
                : tile.tone === 'success'
                  ? 'text-success-text'
                  : 'text-foreground',
            )}
          >
            {formatNumber(tile.value, locale)}
          </div>
        </div>
      ))}
    </div>
  );
}
