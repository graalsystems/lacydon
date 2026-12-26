// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { EyeIcon, HistoryIcon, RotateCcwIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { patchWorkflow, type ContractWorkflow, type ContractWorkflowRevision } from '@/api/contract';
import { queryKeys, workflowRevisionQuery, workflowRevisionsQuery } from '@/api/queries';
import {
  asPage,
  Can,
  classifyError,
  errorDetail,
  ResourceListPage,
  ResourceState,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { CodeBlock } from '@/components/ui/code-block';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import { RevealedSecretsDialog } from '@/features/jobs/job-alerts';
import type { RevealedSecret } from '@/features/jobs/job-alerts-model';
import { EntityRef } from '@/features/references/entity-ref';
import { ConfirmDialog } from '@/features/security/confirm-dialog';
import { formatRelative } from '@/lib/format';
import { DefinitionGraph } from './graph/definition-graph';
import { latestRevision, restorePatch } from './graph/revisions';
import { revealedWorkflowSecrets } from './graph/settings-model';
import { definitionJson } from './graph/workflow-graph';
import { workflowRule } from '@/features/workflows/workflow-permissions';

/**
 * "History" tab of a workflow (ADR 0102 §6): one row per saved definition, the display
 * of a revision (read-only graph and JSON) and "Restore", which saves its definition through a
 * JSON Patch against the current workflow — the server makes a new revision of it.
 */
export function WorkflowHistoryTab({
  tenantId,
  projectId,
  workflowId,
  workflow,
}: {
  tenantId: string;
  projectId: string;
  workflowId: string;
  workflow: ContractWorkflow | undefined;
}) {
  const { t, i18n } = useTranslation();
  const revisions = useQuery(workflowRevisionsQuery(tenantId, workflowId));
  const [selected, setSelected] = useState<number | null>(null);
  const latest = latestRevision(revisions.data ?? []);
  const now = new Date();

  const columns: ListColumn<ContractWorkflowRevision>[] = [
    {
      id: 'revision',
      header: t('workflowEditor.history.columns.revision'),
      sortValue: (row) => row.revision ?? 0,
      cell: (row) => (
        <span className="inline-flex items-center gap-2">
          <span className="font-mono text-xs">#{row.revision ?? '—'}</span>
          {row.revision === latest && (
            <Badge variant="outline" className="text-2xs" data-testid="workflow-revision-current">
              {t('workflowEditor.history.current')}
            </Badge>
          )}
        </span>
      ),
    },
    {
      id: 'created',
      header: t('workflowEditor.history.columns.created'),
      sortValue: (row) => row.created ?? '',
      cell: (row) =>
        row.created ? (
          <time
            dateTime={row.created}
            title={formatDateTime(row.created, i18n.language)}
            className="text-muted-foreground"
          >
            {formatRelative(new Date(row.created), now, i18n.language)}
          </time>
        ) : (
          '—'
        ),
    },
    {
      id: 'author',
      header: t('workflowEditor.history.columns.author'),
      cell: (row) => <EntityRef tenantId={tenantId} kind="principal" id={row.author} />,
    },
    {
      id: 'name',
      header: t('workflowEditor.history.columns.name'),
      cell: (row) => <span className="font-mono text-xs">{row.name ?? '—'}</span>,
    },
    {
      id: 'steps',
      header: t('workflowEditor.history.columns.steps'),
      align: 'end',
      sortValue: (row) => row.tasks_count ?? 0,
      cell: (row) => (
        <span className="text-muted-foreground tabular-nums">
          {t('workflowEditor.history.stepCount', { count: row.tasks_count ?? 0 })}
        </span>
      ),
    },
  ];

  return (
    <div className="space-y-6">
      <ResourceListPage<ContractWorkflowRevision>
        title={t('workflowEditor.history.title')}
        description={t('workflowEditor.history.description')}
        state={{ isPending: revisions.isPending, error: revisions.error, data: asPage(revisions.data) }}
        columns={columns}
        rowKey={(row) => String(row.revision ?? '')}
        rowActions={(row) =>
          row.revision === undefined ? null : (
            <Button
              variant={row.revision === selected ? 'secondary' : 'ghost'}
              size="sm"
              onClick={() => setSelected(row.revision ?? null)}
              aria-label={t('workflowEditor.history.viewLabel', { revision: row.revision })}
              data-testid={`workflow-revision-view-${row.revision}`}
            >
              <EyeIcon />
              {t('workflowEditor.history.view')}
            </Button>
          )
        }
        defaultSort={{ columnId: 'revision', direction: 'desc' }}
        pagination={{ mode: 'client', size: 10 }}
        empty={{
          title: t('workflowEditor.history.empty'),
          description: t('workflowEditor.history.emptyHelp'),
        }}
        testId="workflow-revisions"
      />
      {selected !== null && (
        <RevisionView
          key={selected}
          tenantId={tenantId}
          projectId={projectId}
          workflowId={workflowId}
          revision={selected}
          current={workflow}
          isLatest={selected === latest}
          onRestored={() => setSelected(null)}
        />
      )}
    </div>
  );
}

function RevisionView({
  tenantId,
  projectId,
  workflowId,
  revision,
  current,
  isLatest,
  onRestored,
}: {
  tenantId: string;
  projectId: string;
  workflowId: string;
  revision: number;
  current: ContractWorkflow | undefined;
  isLatest: boolean;
  onRestored: () => void;
}) {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const query = useQuery(workflowRevisionQuery(tenantId, workflowId, revision));
  const [confirming, setConfirming] = useState(false);
  const [revealed, setRevealed] = useState<RevealedSecret[]>([]);
  const definition = query.data?.definition;
  const operations = current && definition ? restorePatch(current, definition) : [];

  const restore = useMutation({
    mutationFn: () => patchWorkflow(workflowId, operations),
    onSuccess: async (saved) => {
      setConfirming(false);
      toast.success(t('workflowEditor.history.restored', { revision }));
      await queryClient.invalidateQueries({ queryKey: queryKeys.workflow(tenantId, workflowId) });
      const secrets = revealedWorkflowSecrets(saved?.['notifications']);
      if (secrets.length > 0) setRevealed(secrets);
      else onRestored();
    },
    onError: (error) =>
      toast.error(t('workflowEditor.history.restoreFailed'), { description: errorDetail(error) }),
  });

  if (query.isPending) return <ResourceState kind="loading" rows={4} />;
  if (query.error)
    return (
      <ResourceState
        kind={classifyError(query.error)}
        detail={errorDetail(query.error)}
        error={query.error}
      />
    );
  if (!definition) return <ResourceState kind="not-found" />;

  const identical = operations.length === 0;
  return (
    <section className="space-y-3 rounded-xl border bg-surface-1 p-4" data-testid="workflow-revision">
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div className="min-w-0">
          <h3 className="flex items-center gap-2 text-control font-medium text-foreground">
            <HistoryIcon className="size-4 text-muted-foreground" aria-hidden />
            {t('workflowEditor.history.revisionTitle', { revision })}
          </h3>
          <p className="text-2xs text-muted-foreground">
            {t('workflowEditor.history.revisionMeta', {
              date: query.data?.created ? formatDateTime(query.data.created, i18n.language) : '—',
            })}{' '}
            <EntityRef tenantId={tenantId} kind="principal" id={query.data?.author} />
          </p>
        </div>
        <div className="flex items-center gap-3">
          <span className="text-2xs text-muted-foreground" data-testid="workflow-revision-diff">
            {identical
              ? t('workflowEditor.history.identical')
              : t('workflowEditor.history.changes', { count: operations.length })}
          </span>
          <Can {...workflowRule('/workflow/edit', workflowId, projectId)} mode="disable">
            <Button
              onClick={() => setConfirming(true)}
              disabled={identical || isLatest || !current}
              data-testid="workflow-revision-restore"
            >
              <RotateCcwIcon />
              {t('workflowEditor.history.restore')}
            </Button>
          </Can>
        </div>
      </div>
      <Tabs defaultValue="graph">
        <TabsList>
          <TabsTrigger value="graph" data-testid="workflow-revision-tab-graph">
            {t('workflowEditor.tabs.graph')}
          </TabsTrigger>
          <TabsTrigger value="json" data-testid="workflow-revision-tab-json">
            {t('workflowEditor.tabs.json')}
          </TabsTrigger>
        </TabsList>
        <TabsContent value="graph">
          {(definition.tasks ?? []).length > 0 ? (
            <DefinitionGraph workflow={definition} testId="workflow-revision-graph" />
          ) : (
            <p className="text-control text-muted-foreground">{t('workflows.detail.noTasks')}</p>
          )}
        </TabsContent>
        <TabsContent value="json">
          <CodeBlock
            code={definitionJson(definition)}
            label={t('workflowEditor.json.label')}
            maxHeight="max-h-96"
            data-testid="workflow-revision-json"
          />
        </TabsContent>
      </Tabs>

      <ConfirmDialog
        open={confirming}
        onOpenChange={setConfirming}
        title={t('workflowEditor.history.confirmTitle', { revision })}
        description={t('workflowEditor.history.confirmDescription', { count: operations.length })}
        confirmLabel={t('workflowEditor.history.restore')}
        pending={restore.isPending}
        onConfirm={() => restore.mutate()}
        testId="workflow-revision-confirm"
      />
      <RevealedSecretsDialog
        revealed={revealed}
        onDone={() => {
          setRevealed([]);
          onRestored();
        }}
      />
    </section>
  );
}

const formatDateTime = (value: string, locale: string): string =>
  new Intl.DateTimeFormat(locale, { dateStyle: 'medium', timeStyle: 'short' }).format(new Date(value));
