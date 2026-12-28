// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import {
  BookOpenIcon,
  CodeXmlIcon,
  ExternalLinkIcon,
  GaugeIcon,
  LayoutDashboardIcon,
  NotebookPenIcon,
  PlayIcon,
  PlusIcon,
  SigmaIcon,
  SquareIcon,
  UploadIcon,
  type LucideIcon,
} from 'lucide-react';
import { useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { infrastructuresQuery, instanceTypesQuery, projectsQuery } from '@/api/queries';
import {
  Can,
  classifyError,
  errorDetail,
  PageHeader,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  ResourceState,
  problemDescription,
  type DetailTab,
  type FieldOption,
  type ListColumn,
} from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Spinner } from '@/components/ui/spinner';
import { DeleteAction } from '@/features/access/delete-action';
import { ResourceAccess } from '@/features/access/assignment-lists';
import { DefinitionList, DefinitionRow, LabelChips } from '@/features/data/definition';
import { recallProject } from '@/features/shell/current-project';
import { formatRelative } from '@/lib/format';
import { adminHref, WORKSPACE_KINDS, type WorkspaceKind } from '../admin-href';
import { LogEntriesTab } from '../shared/log-entries';
import { OwnerName } from '../shared/owner';
import { parseQuotaExceeded, quotaExceededText, withQuotaReason } from '../shared/quota-exceeded';
import { ResourceStatusBadge } from '../shared/status';
import { UsagePanel } from '@/features/usage/usage-panel';
import { instanceTypeOptionLabel } from '@/lib/instance-type-format';
import { WorkloadIcon } from '@/components/ui/tech-icon';
import { WORKSPACE_TABS, type WorkspaceTab } from '../shared/tabs';
import {
  canOpen,
  createWorkspace,
  deleteWorkspace,
  isTransitioning,
  isUp,
  openWorkspaceSession,
  patchWorkspace,
  startWorkspace,
  stopWorkspace,
  uploadToWorkspace,
  workspaceKeys,
  workspaceLogsQuery,
  workspaceQuery,
  workspacesQuery,
  type ContractWorkspace,
  type WorkspaceInput,
} from './workspace-api';
import {
  isUploadPath,
  isWorkspaceType,
  toWorkspaceEditPayload,
  toWorkspacePayload,
  workspaceDefaults,
  workspaceEditFields,
  workspaceEditSchema,
  workspaceEditValues,
  withCurrentProject,
  workspaceFields,
  workspaceSchema,
  WORKSPACE_TYPES,
  type WorkspaceType,
} from './workspace-forms';
import { EntityRef } from '@/features/references/entity-ref';

const ICONS: Record<WorkspaceType, LucideIcon> = {
  jupyter: NotebookPenIcon,
  vscode: CodeXmlIcon,
  rstudio: SigmaIcon,
  grafana: GaugeIcon,
  superset: LayoutDashboardIcon,
  metabase: LayoutDashboardIcon,
  zeppelin: BookOpenIcon,
  'sas-studio': SigmaIcon,
};

/**
 * Types without a working folder: uploading files answers 400 there (`WORKSPACE_INVALID`), the
 * "Files" tab is not offered.
 */
const WITHOUT_FILES: readonly string[] = ['grafana', 'superset', 'metabase'];

const isWorkspaceKind = (type: string | undefined): type is WorkspaceKind =>
  WORKSPACE_KINDS.some((kind) => kind === type);

const createGuard = (tenantId: string) => ({
  permission: '/workspace/create',
  resource: { type: 'tenant', id: tenantId },
});

function TypeLabel({ type }: { type: string | undefined }) {
  const { t } = useTranslation();
  if (!isWorkspaceType(type)) return <span className="text-muted-foreground">{type ?? '—'}</span>;
  return (
    <span className="inline-flex items-center gap-2 whitespace-nowrap">
      <WorkloadIcon
        kind="workspace"
        type={type}
        fallback={ICONS[type]}
        className="size-3.5 text-muted-foreground"
      />
      {t(`admin.workspaces.types.${type}`)}
    </span>
  );
}

/**
 * "Open": an OUTBOUND tab to the workspace's host (ADR 0028), never an iframe.
 * The tab is opened on click (otherwise the pop-up blocker rejects it after the wait), then directed
 * to the workspace once the session is set; a refusal (permission, 501) closes the tab and says so. As long as
 * the workspace is not running, an inert button says why (cold start: "40 s").
 */
export function OpenWorkspace({
  workspace,
  size = 'sm',
}: {
  workspace: ContractWorkspace;
  size?: 'sm' | 'default';
}) {
  const { t } = useTranslation();
  const [opening, setOpening] = useState(false);
  if (canOpen(workspace)) {
    const workspaceId = workspace.id ?? '';
    const publicUrl = workspace.public_url;
    const open = async () => {
      const tab = window.open('about:blank', '_blank');
      setOpening(true);
      try {
        const url = await openWorkspaceSession(workspaceId, publicUrl);
        if (tab) {
          tab.opener = null;
          tab.location.href = url;
        } else {
          window.location.assign(url);
        }
      } catch (error) {
        tab?.close();
        toast.error(t('admin.workspaces.openFailed'), { description: errorDetail(error) });
      } finally {
        setOpening(false);
      }
    };
    return (
      <Button
        size={size}
        disabled={opening}
        onClick={() => void open()}
        data-testid={`workspace-open-${workspace.id ?? ''}`}
      >
        {opening ? <Spinner /> : <ExternalLinkIcon />}
        {t('admin.workspaces.open')}
      </Button>
    );
  }
  const starting = workspace.status === 'starting' || workspace.status === 'pending';
  const closed =
    workspace.status === 'unknown' ? t('admin.statuses.unknown') : t('admin.workspaces.notRunning');
  return (
    <Button size={size} variant="outline" disabled data-testid={`workspace-open-${workspace.id ?? ''}`}>
      {starting ? <Spinner /> : <ExternalLinkIcon />}
      {starting ? t('admin.workspaces.starting') : closed}
    </Button>
  );
}

/**
 * "Start" / "Stop" (#55, debt 58): `POST /workspaces/{id}/start|stop`, 202 without a body.
 * The status feedback comes from RE-READING: the workspace is read again (and, while it is starting, every
 * 2 s — `workspaceQuery`), the status badge follows. Permission: `/workspace/edit` on the workspace (the
 * backend also accepts `/project/edit` on its project); without it, the button is greyed out and says
 * why. A refusal (403), a vanished workspace (404), an infrastructure not found (400) or a switched-off
 * feature (501) are reported in a toast, translated.
 */
export function WorkspacePower({ workspace, ...rest }: WorkspacePowerProps) {
  // Its state cannot be read: it may be running, it may not. Both are offered.
  const actions = workspace.status === 'unknown' ? [false, true] : [isUp(workspace.status)];
  return actions.map((up) => <PowerButton key={String(up)} up={up} workspace={workspace} {...rest} />);
}

interface WorkspacePowerProps {
  tenantId: string;
  workspace: ContractWorkspace;
  size?: 'sm' | 'default';
}

/** "Stop" for a workspace taken as `up`, otherwise "Start". */
function PowerButton({ tenantId, workspace, size = 'sm', up }: WorkspacePowerProps & { up: boolean }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const workspaceId = workspace.id ?? '';
  const power = useMutation({
    mutationFn: () => (up ? stopWorkspace(workspaceId) : startWorkspace(workspaceId)),
    onSuccess: async () => {
      toast.success(
        up
          ? t('admin.workspaces.power.stopping', { name: workspace.name ?? workspaceId })
          : t('admin.workspaces.power.starting', { name: workspace.name ?? workspaceId }),
      );
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: workspaceKeys.workspace(tenantId, workspaceId) }),
        queryClient.invalidateQueries({ queryKey: workspaceKeys.all(tenantId) }),
      ]);
    },
    onError: (error) => {
      const kind = classifyError(error);
      // F8.12: starting beyond runs.cpu.max / runs.memory.max (or job.*) → 400 QUOTA_EXCEEDED,
      // reported with the quota key, the cap, the usage and the request — not a generic "error".
      const quota = parseQuotaExceeded(error);
      toast.error(up ? t('admin.workspaces.power.stopFailed') : t('admin.workspaces.power.startFailed'), {
        description: quota
          ? quotaExceededText(t, quota)
          : kind === 'forbidden'
            ? t('admin.workspaces.power.forbidden')
            : kind === 'not-found'
              ? t('admin.workspaces.power.notFound')
              : problemDescription(t, kind, error),
      });
    },
  });
  return (
    <Can permission="/workspace/edit" resource={{ type: 'workspace', id: workspaceId }} mode="disable">
      <Button
        size={size}
        variant="outline"
        disabled={power.isPending || isTransitioning(workspace.status)}
        onClick={() => power.mutate()}
        data-testid={`workspace-${up ? 'stop' : 'start'}-${workspaceId}`}
      >
        {power.isPending ? <Spinner /> : up ? <SquareIcon /> : <PlayIcon />}
        {up ? t('admin.workspaces.power.stop') : t('admin.workspaces.power.start')}
      </Button>
    </Can>
  );
}

/** The owning project: a link to its overview, its name if known. */
function ProjectLink({ tenantId, projectId }: { tenantId: string; projectId: string | undefined }) {
  const { t } = useTranslation();
  return (
    <EntityRef
      tenantId={tenantId}
      kind="project"
      id={projectId}
      empty={t('admin.workspaces.fields.noProject')}
    />
  );
}

/**
 * Workspaces (porting README #84; review C13). Without `kind`: all of them, with a filter by type;
 * with `kind` (Jupyter, VS Code, RStudio navigation entries): those of that type. A workspace that
 * is starting is read again every 2 s (`workspacesQuery`).
 */
export function WorkspacesPage({ tenantId, kind }: { tenantId: string; kind?: WorkspaceKind }) {
  const { t, i18n } = useTranslation();
  const navigate = useNavigate();
  const workspaces = useQuery(workspacesQuery(tenantId));
  const now = new Date();
  // Filter by type IN MEMORY (the contract has none): the total follows, otherwise an empty list of that
  // type would show "no results" instead of the empty state.
  const ofKind = kind ? workspaces.data?.items.filter((workspace) => workspace.type === kind) : undefined;
  const data =
    workspaces.data && ofKind
      ? { ...workspaces.data, items: ofKind, total: ofKind.length, pages: 1 }
      : workspaces.data;
  const columns: ListColumn<ContractWorkspace>[] = [
    {
      id: 'name',
      header: t('admin.workspaces.columns.name'),
      sortValue: (workspace) => workspace.name ?? '',
      cell: (workspace) => (
        <span className="font-mono text-xs text-foreground">{workspace.name ?? workspace.id}</span>
      ),
    },
    {
      id: 'type',
      header: t('admin.workspaces.columns.type'),
      cell: (workspace) => <TypeLabel type={workspace.type} />,
    },
    {
      id: 'status',
      header: t('admin.workspaces.columns.status'),
      sortValue: (workspace) => workspace.status ?? '',
      cell: (workspace) => <ResourceStatusBadge status={workspace.status} />,
    },
    {
      id: 'project',
      header: t('admin.workspaces.columns.project'),
      cell: (workspace) => <ProjectLink tenantId={tenantId} projectId={workspace.project_id} />,
    },
    {
      id: 'instance',
      header: t('admin.workspaces.columns.instanceType'),
      cell: (workspace) => (
        <span className="font-mono text-2xs text-muted-foreground">{workspace.instance_type ?? '—'}</span>
      ),
    },
    {
      id: 'owner',
      header: t('admin.workspaces.columns.owner'),
      cell: (workspace) => <OwnerName tenantId={tenantId} owner={workspace.owner} />,
    },
    {
      id: 'updated',
      header: t('admin.common.updated'),
      align: 'end',
      className: 'whitespace-nowrap',
      sortValue: (workspace) => workspace.updated ?? '',
      cell: (workspace) => (
        <span className="text-muted-foreground">
          {workspace.updated ? formatRelative(new Date(workspace.updated), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];
  return (
    <ResourceListPage<ContractWorkspace>
      title={kind ? t(`admin.workspaces.types.${kind}`) : t('admin.workspaces.title')}
      description={kind ? t(`admin.workspaces.kindSubtitle.${kind}`) : t('admin.workspaces.subtitle')}
      state={{ isPending: workspaces.isPending, error: workspaces.error, data }}
      columns={columns}
      rowKey={(workspace) => workspace.id ?? ''}
      rowHref={(workspace) => (workspace.id ? adminHref.workspace(tenantId, workspace.id) : undefined)}
      rowActions={(workspace) => (
        <span className="inline-flex items-center justify-end gap-1.5">
          <WorkspacePower tenantId={tenantId} workspace={workspace} />
          <OpenWorkspace workspace={workspace} />
        </span>
      )}
      search={{
        placeholder: t('admin.workspaces.searchPlaceholder'),
        text: (workspace) => `${workspace.name ?? ''} ${workspace.description ?? ''}`,
      }}
      filters={
        kind
          ? []
          : [
              {
                id: 'type',
                label: t('admin.workspaces.columns.type'),
                options: WORKSPACE_TYPES.map((type) => ({
                  value: type,
                  label: t(`admin.workspaces.types.${type}`),
                })),
                match: (workspace, value) => workspace.type === value,
              },
            ]
      }
      defaultSort={{ columnId: 'updated', direction: 'desc' }}
      pagination={{ mode: 'client', size: 20 }}
      primaryAction={{
        label: t('admin.workspaces.new'),
        icon: PlusIcon,
        onClick: () =>
          void navigate({ to: adminHref.newWorkspace(tenantId), search: { type: kind ?? 'jupyter' } }),
        ...createGuard(tenantId),
      }}
      empty={{
        title: t('admin.workspaces.empty.title'),
        description: t('admin.workspaces.empty.description'),
      }}
      testId="workspaces-list"
    />
  );
}

/** Projects offered as owner (#55): those of the tenant, by name. */
function useProjectOptions(tenantId: string) {
  const projects = useQuery(projectsQuery(tenantId));
  const options = (projects.data?.items ?? [])
    .filter((project): project is typeof project & { id: string } => Boolean(project.id))
    .map((project): FieldOption => ({ value: project.id, label: project.name ?? project.id }));
  return { options, isPending: projects.isPending, error: projects.error };
}

/**
 * Form selectors: instance types ("4 vCPU · 8Gi"), infrastructures and projects of the
 * tenant. An unreadable project list (403) does not block creation: the workspace is created without a project.
 */
function useWorkspaceCatalogs(tenantId: string) {
  const instanceTypes = useQuery(instanceTypesQuery(tenantId));
  const infrastructures = useQuery(infrastructuresQuery(tenantId));
  const projects = useProjectOptions(tenantId);
  const catalogs = {
    instanceTypes: (instanceTypes.data ?? [])
      .filter((type): type is typeof type & { id: string } => Boolean(type.id))
      .map((type): FieldOption => ({
        value: type.id,
        label: instanceTypeOptionLabel(type, type.id),
      })),
    infrastructures: (infrastructures.data ?? [])
      .filter((item): item is typeof item & { id: string } => Boolean(item.id))
      .map((item): FieldOption => ({ value: item.id, label: item.name ?? item.id })),
    projects: projects.options,
  };
  return {
    catalogs,
    isPending:
      instanceTypes.isPending || infrastructures.isPending || (projects.isPending && !projects.error),
    error: instanceTypes.error ?? infrastructures.error,
  };
}

/** New workspace (porting README #85): the shortest form of the legacy, kept short. */
export function WorkspaceCreatePage({ tenantId, type }: { tenantId: string; type: WorkspaceType }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const { catalogs, isPending, error } = useWorkspaceCatalogs(tenantId);
  const create = useMutation({
    // F8.12: a quota refusal (400 QUOTA_EXCEEDED) reaches the form banner with its translated
    // reason (key, cap, usage, request), instead of the backend's English `message`.
    mutationFn: (payload: WorkspaceInput) =>
      createWorkspace(payload).catch((error: unknown) => {
        throw withQuotaReason(t, error);
      }),
    onSuccess: async (workspace) => {
      toast.success(t('admin.workspaces.created', { name: workspace.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: workspaceKeys.all(tenantId) });
      await navigate({
        to: workspace.id ? adminHref.workspace(tenantId, workspace.id) : adminHref.workspaces(tenantId),
      });
    },
  });
  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('admin.workspaces.newTitle')} description={t('admin.workspaces.newSubtitle')} />
      {isPending ? (
        <ResourceState kind="loading" rows={4} />
      ) : error ? (
        <ResourceState kind={classifyError(error)} detail={errorDetail(error)} error={error} />
      ) : (
        <ResourceForm
          mode="create"
          schema={workspaceSchema(t, catalogs)}
          fields={workspaceFields(t, catalogs)}
          initialValues={workspaceDefaults(type, catalogs, recallProject(tenantId))}
          toPayload={toWorkspacePayload}
          onCreate={(payload) => create.mutateAsync(payload as WorkspaceInput)}
          onCancel={() => void navigate({ to: adminHref.workspaces(tenantId) })}
          permission={createGuard(tenantId)}
          testId="workspace-form"
        />
      )}
    </div>
  );
}

/** Upload files into the workspace (`POST /workspaces/{id}/files?path=`), under a chosen folder. */
function FilesTab({ workspaceId }: { workspaceId: string }) {
  const { t } = useTranslation();
  const input = useRef<HTMLInputElement>(null);
  const [path, setPath] = useState('/');
  const valid = isUploadPath(path);
  const upload = useMutation({
    mutationFn: (files: File[]) => uploadToWorkspace(workspaceId, path, files),
    onSuccess: (_result, files) =>
      toast.success(t('admin.workspaces.files.uploaded', { count: files.length, path })),
    onError: (error) =>
      toast.error(
        t('admin.workspaces.files.failed', {
          detail: errorDetail(error) ?? t('security.common.unknownDetail'),
        }),
      ),
  });
  return (
    <div className="max-w-3xl space-y-3" data-testid="workspace-files">
      <p className="text-control text-muted-foreground">{t('admin.workspaces.files.hint')}</p>
      <div className="flex flex-wrap items-end gap-2">
        <label className="space-y-1 text-control">
          <span className="block text-muted-foreground">{t('admin.workspaces.files.path')}</span>
          <Input
            value={path}
            onChange={(event) => setPath(event.target.value)}
            aria-invalid={!valid}
            className="h-8 w-72 font-mono text-xs"
            data-testid="workspace-files-path"
          />
        </label>
        <input
          ref={input}
          type="file"
          multiple
          className="sr-only"
          aria-label={t('admin.workspaces.files.input')}
          data-testid="workspace-files-input"
          onChange={(event) => {
            const selected = Array.from(event.target.files ?? []);
            event.target.value = '';
            if (selected.length > 0) upload.mutate(selected);
          }}
        />
        <Button
          size="sm"
          onClick={() => input.current?.click()}
          disabled={!valid || upload.isPending}
          data-testid="workspace-files-upload"
        >
          {upload.isPending ? <Spinner /> : <UploadIcon />}
          {t('admin.workspaces.files.upload')}
        </Button>
      </div>
      {!valid && <p className="text-2xs text-danger-text">{t('admin.workspaces.files.invalidPath')}</p>}
    </div>
  );
}

export function WorkspaceDetailPage({
  tenantId,
  workspaceId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  workspaceId: string;
  tab: WorkspaceTab;
  onTabChange: (tab: WorkspaceTab) => void;
}) {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const workspace = useQuery(workspaceQuery(tenantId, workspaceId));
  const projects = useProjectOptions(tenantId);
  const name = workspace.data?.name ?? workspaceId;
  const resource = { type: 'workspace', id: workspaceId };
  const save = useMutation({
    mutationFn: (operations: Parameters<typeof patchWorkspace>[1]) => patchWorkspace(workspaceId, operations),
    onSuccess: async () => {
      toast.success(t('admin.common.saved'));
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: workspaceKeys.workspace(tenantId, workspaceId) }),
        queryClient.invalidateQueries({ queryKey: workspaceKeys.all(tenantId) }),
      ]);
    },
  });
  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('admin.workspaces.detail.tabs.summary'),
      content: () =>
        workspace.data ? (
          <div className="max-w-3xl space-y-4">
            <DefinitionList testId="workspace-summary">
              <DefinitionRow label={t('admin.workspaces.columns.type')}>
                <TypeLabel type={workspace.data.type} />
              </DefinitionRow>
              <DefinitionRow label={t('admin.workspaces.fields.version')}>
                <span className="font-mono text-xs">{workspace.data.version ?? '—'}</span>
              </DefinitionRow>
              <DefinitionRow label={t('admin.workspaces.columns.status')}>
                <ResourceStatusBadge status={workspace.data.status} />
              </DefinitionRow>
              <DefinitionRow label={t('admin.workspaces.columns.instanceType')}>
                <span className="font-mono text-xs">{workspace.data.instance_type ?? '—'}</span>
              </DefinitionRow>
              <DefinitionRow label={t('admin.workspaces.fields.project')}>
                <span data-testid="workspace-project">
                  <ProjectLink tenantId={tenantId} projectId={workspace.data.project_id} />
                </span>
              </DefinitionRow>
              <DefinitionRow label={t('admin.workspaces.fields.infrastructure')}>
                <EntityRef tenantId={tenantId} kind="infrastructure" id={workspace.data.infrastructure_id} />
              </DefinitionRow>
              <DefinitionRow label={t('admin.workspaces.columns.owner')}>
                <OwnerName tenantId={tenantId} owner={workspace.data.owner} />
              </DefinitionRow>
              <DefinitionRow label={t('admin.workspaces.fields.publicUrl')}>
                <span className="font-mono text-2xs text-muted-foreground" data-testid="workspace-public-url">
                  {workspace.data.public_url ?? '—'}
                </span>
              </DefinitionRow>
              <DefinitionRow label={t('admin.common.labels')}>
                <LabelChips labels={workspace.data.labels} />
              </DefinitionRow>
              <DefinitionRow label={t('admin.common.created')}>
                <span className="text-muted-foreground">
                  {workspace.data.created
                    ? formatRelative(new Date(workspace.data.created), new Date(), i18n.language)
                    : '—'}
                </span>
              </DefinitionRow>
            </DefinitionList>
            <p className="text-control text-muted-foreground">{workspace.data.description || '—'}</p>
            <p className="rounded-lg border bg-surface-2 px-3 py-2 text-control text-muted-foreground">
              {t('admin.workspaces.detail.gateway')}
            </p>
          </div>
        ) : null,
    },
    {
      id: 'logs',
      label: t('admin.workspaces.detail.tabs.logs'),
      content: () => (
        <LogEntriesTab
          query={workspaceLogsQuery(tenantId, workspaceId)}
          empty={t('admin.workspaces.detail.noLogs')}
          testId="workspace-logs"
        />
      ),
    },
    ...(WITHOUT_FILES.includes(workspace.data?.type ?? '')
      ? []
      : [
          {
            id: 'files',
            label: t('admin.workspaces.detail.tabs.files'),
            permission: '/workspace/edit',
            resource,
            content: () => <FilesTab workspaceId={workspaceId} />,
          },
        ]),
    {
      id: 'definition',
      label: t('admin.workspaces.detail.tabs.definition'),
      permission: '/workspace/edit',
      resource,
      content: () =>
        workspace.data ? (
          <div className="max-w-3xl">
            <ResourceForm
              mode="edit"
              original={workspace.data}
              schema={workspaceEditSchema(t, workspace.data.name)}
              fields={workspaceEditFields(t, withCurrentProject(projects.options, workspace.data.project_id))}
              initialValues={workspaceEditValues(workspace.data)}
              toPayload={(values) =>
                toWorkspaceEditPayload(workspace.data as Record<string, unknown>, values)
              }
              onPatch={(operations) => save.mutateAsync(operations)}
              testId="workspace-definition"
            />
          </div>
        ) : null,
    },
    {
      id: 'usage',
      label: t('resourceUsage.tab'),
      content: () => <UsagePanel tenantId={tenantId} scope={{ kind: 'workspace', workspaceId }} />,
    },
    {
      id: 'access',
      label: t('admin.workspaces.detail.tabs.access'),
      content: () => (
        <ResourceAccess
          tenantId={tenantId}
          resource={resource}
          title={t('admin.common.accessTitle')}
          empty={{ title: t('admin.common.accessEmpty') }}
          testId="workspace-access"
        />
      ),
    },
  ];
  return (
    <ResourceDetailPage
      title={<span className="font-mono">{name}</span>}
      status={<ResourceStatusBadge status={workspace.data?.status} />}
      description={workspace.data ? <TypeLabel type={workspace.data.type} /> : ''}
      backTo={
        isWorkspaceKind(workspace.data?.type)
          ? adminHref.workspacesOfKind(tenantId, workspace.data.type)
          : adminHref.workspaces(tenantId)
      }
      backLabel={t('admin.workspaces.title')}
      state={{
        isPending: workspace.isPending,
        error: workspace.error,
        found: !workspace.isSuccess || Boolean(workspace.data?.id),
      }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(WORKSPACE_TABS.parse(next))}
      actions={
        <>
          {workspace.data && <WorkspacePower tenantId={tenantId} workspace={workspace.data} size="default" />}
          {workspace.data && <OpenWorkspace workspace={workspace.data} size="default" />}
          <DeleteAction
            label={t('admin.workspaces.detail.delete')}
            confirm={t('admin.workspaces.detail.confirmDelete', { name })}
            deleted={t('admin.workspaces.detail.deleted', { name })}
            permission="/workspace/delete"
            resource={resource}
            remove={() => deleteWorkspace(workspaceId)}
            invalidate={[workspaceKeys.all(tenantId)]}
            backTo={adminHref.workspaces(tenantId)}
            testId="workspace-delete"
          />
        </>
      }
      testId="workspace-detail"
    />
  );
}
