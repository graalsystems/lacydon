// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { HistoryIcon, KeyRoundIcon, PowerIcon, TrashIcon, WebhookIcon, ZapIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import {
  createTrigger,
  deleteTrigger,
  patchTrigger,
  rotateTriggerSecret,
  type ContractTrigger,
  type ContractTriggerEvent,
} from '@/api/contract';
import {
  infrastructuresQuery,
  jobsQuery,
  queryKeys,
  triggerEventsQuery,
  triggersQuery,
  workflowsQuery,
} from '@/api/queries';
import {
  asPage,
  Can,
  ResourceForm,
  ResourceListPage,
  ResourceState,
  StatusBadge,
  type ListColumn,
  type RunStatus,
} from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { CodeBlock } from '@/components/ui/code-block';
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { CopyValue } from '@/features/access/copy-value';
import { bucketsQuery } from '@/features/data/buckets/bucket-api';
import { usableInfrastructures } from '@/features/runs/infrastructure-choice';
import { formatRelative } from '@/lib/format';
import { runtimeEnv } from '@/lib/env';
import {
  toTriggerPayload,
  triggerDefaults,
  triggerFields,
  triggerSchema,
  webhookCurl,
  webhookUrl,
} from './orchestration-forms';
import { EntityRef } from '@/features/references/entity-ref';
import type { ReferenceKind } from '@/features/references/reference-kinds';
import { useReferenceName } from '@/features/references/use-reference';

/** L'URL du webhook : celle que rend l'API (son adresse PUBLIQUE, `hook_url`), à défaut celle de la console. */
export function triggerHookUrl(trigger: ContractTrigger): string {
  if (trigger.hook_url) return trigger.hook_url;
  return webhookUrl(runtimeEnv().apiUrl, window.location.origin, trigger.id ?? '');
}

/** La sorte de référence d'une source ou d'une cible de déclencheur (`job`, `workflow`, `bucket`). */
const targetKind = (kind: string | undefined): ReferenceKind =>
  kind === 'workflow' ? 'workflow' : kind === 'bucket' ? 'bucket' : 'job';

const eventStatus = (status: string | undefined): RunStatus =>
  status === 'fired'
    ? 'succeeded'
    : status === 'failed'
      ? 'failed'
      : status === 'duplicate'
        ? 'skipped'
        : 'pending';

/**
 * Les déclencheurs sur événement d'un projet (2026-10-10, ADR 0046) : liste, création (fin d'un run,
 * objet déposé, webhook signé), activation, suppression, journal des événements et, pour un webhook,
 * son URL, la règle de signature et la rotation du secret. Le secret n'est affiché QU'UNE fois (création,
 * rotation), dans l'état local de la fenêtre qui le montre ; aucune lecture ne le rend (caviardé).
 * Le droit exigé par le backend : `/run/create` sur la cible ou le projet (`TriggerManager`).
 */
export function TriggersPage({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const triggers = useQuery(triggersQuery(tenantId, projectId));
  const jobs = useQuery(jobsQuery(tenantId, projectId));
  const projectName = useReferenceName(tenantId, 'project', projectId);
  const workflows = useQuery(workflowsQuery(tenantId, projectId, 0, 200));
  const buckets = useQuery(bucketsQuery(tenantId));
  const infrastructures = useQuery(infrastructuresQuery(tenantId));
  const [creating, setCreating] = useState(false);
  const [revealed, setRevealed] = useState<ContractTrigger | null>(null);
  const [eventsOf, setEventsOf] = useState<ContractTrigger | null>(null);
  const [webhookOf, setWebhookOf] = useState<ContractTrigger | null>(null);
  const resource = { type: 'project', id: projectId };
  const now = new Date();
  const refresh = () => queryClient.invalidateQueries({ queryKey: queryKeys.triggers(tenantId, projectId) });

  const jobOptions = (jobs.data?.items ?? []).map((job) => ({
    value: job.id ?? '',
    label: job.name ?? job.id ?? '',
  }));
  const workflowOptions = (workflows.data?.items ?? []).map((wf) => ({
    value: wf.id ?? '',
    label: wf.name ?? wf.id ?? '',
  }));
  const bucketOptions = (buckets.data ?? []).map((bucket) => ({
    value: bucket.id ?? '',
    label: bucket.name ?? bucket.id ?? '',
  }));
  const infrastructureOptions = usableInfrastructures(infrastructures.data).map((item) => ({
    value: item.id,
    label: item.detail ? `${item.name} · ${item.detail}` : item.name,
  }));
  const names = new Map<string, string>(
    [...jobOptions, ...workflowOptions, ...bucketOptions].map((o) => [o.value, o.label]),
  );
  const label = (id: string | undefined) => (id ? (names.get(id) ?? id) : '—');

  const create = useMutation({
    mutationFn: (values: unknown) => createTrigger(projectId, toTriggerPayload(values as never)),
    onSuccess: async (created) => {
      toast.success(t('orchestration.triggers.created', { name: created?.name ?? '' }));
      setCreating(false);
      if (created?.type === 'webhook') setRevealed(created);
      await refresh();
    },
  });
  const toggle = useMutation({
    mutationFn: (trigger: ContractTrigger) =>
      patchTrigger(trigger.id ?? '', [{ op: 'replace', path: '/enabled', value: trigger.enabled === false }]),
    onSuccess: async (updated) => {
      toast.success(
        t('orchestration.triggers.toggled', {
          name: updated?.name ?? '',
          state: t(
            updated?.enabled === false ? 'orchestration.triggers.disabled' : 'orchestration.triggers.enabled',
          ),
        }),
      );
      await refresh();
    },
    onError: () => toast.error(t('orchestration.triggers.toggleFailed')),
  });
  const remove = useMutation({
    mutationFn: (trigger: ContractTrigger) => deleteTrigger(trigger.id ?? '').then(() => trigger),
    onSuccess: async (trigger) => {
      toast.success(t('orchestration.triggers.deleted', { name: trigger.name ?? '' }));
      await refresh();
    },
    onError: () => toast.error(t('orchestration.triggers.deleteFailed')),
  });
  const rotate = useMutation({
    mutationFn: (trigger: ContractTrigger) => rotateTriggerSecret(trigger.id ?? ''),
    onSuccess: (rotated) => {
      toast.success(t('orchestration.triggers.webhook.rotated'));
      setWebhookOf(null);
      setRevealed(rotated ?? null);
    },
    onError: () => toast.error(t('orchestration.triggers.webhook.rotateFailed')),
  });

  const columns: ListColumn<ContractTrigger>[] = [
    {
      id: 'name',
      header: t('orchestration.triggers.columns.name'),
      sortValue: (row) => row.name ?? '',
      cell: (row) => <span className="font-medium text-foreground">{row.name}</span>,
    },
    {
      id: 'type',
      header: t('orchestration.triggers.columns.type'),
      sortValue: (row) => row.type ?? '',
      cell: (row) =>
        t(`orchestration.triggers.types.${row.type ?? 'webhook'}`, { defaultValue: row.type ?? '' }),
    },
    {
      id: 'source',
      header: t('orchestration.triggers.columns.source'),
      sortValue: (row) => label(row.source_id),
      cell: (row) =>
        row.type === 'webhook' ? (
          <span className="text-muted-foreground">—</span>
        ) : (
          <span className="text-xs">
            {t(`orchestration.triggers.kinds.${row.source_kind ?? 'job'}`)} ·{' '}
            <EntityRef
              tenantId={tenantId}
              kind={targetKind(row.source_kind)}
              id={row.source_id}
              scope={{ projectId }}
            />
            {row.prefix ? <span className="font-mono text-muted-foreground"> /{row.prefix}</span> : null}
          </span>
        ),
    },
    {
      id: 'target',
      header: t('orchestration.triggers.columns.target'),
      sortValue: (row) => label(row.target_id),
      cell: (row) => (
        <span className="text-xs">
          {t(`orchestration.triggers.kinds.${row.target_kind ?? 'job'}`)} ·{' '}
          <EntityRef
            tenantId={tenantId}
            kind={targetKind(row.target_kind)}
            id={row.target_id}
            scope={{ projectId }}
          />
        </span>
      ),
    },
    {
      id: 'state',
      header: t('orchestration.triggers.columns.state'),
      sortValue: (row) => (row.enabled === false ? 0 : 1),
      cell: (row) => (
        <span className="inline-flex items-center gap-2">
          <StatusBadge status={row.enabled === false ? 'skipped' : 'running'} />
          <span className="text-2xs text-muted-foreground">
            {t(row.enabled === false ? 'orchestration.triggers.disabled' : 'orchestration.triggers.enabled')}
          </span>
        </span>
      ),
    },
    {
      id: 'lastFired',
      header: t('orchestration.triggers.columns.lastFired'),
      align: 'end',
      sortValue: (row) => row.last_fired_at ?? '',
      cell: (row) => (
        <span className="text-muted-foreground">
          {row.last_fired_at
            ? formatRelative(new Date(row.last_fired_at), now, i18n.language)
            : t('orchestration.triggers.never')}
        </span>
      ),
    },
  ];

  return (
    <>
      <ResourceListPage<ContractTrigger>
        title={t('orchestration.triggers.title')}
        description={
          projectName
            ? t('orchestration.triggers.subtitle', { project: projectName })
            : t('orchestration.triggers.subtitle', { context: 'unnamed' })
        }
        state={{ isPending: triggers.isPending, error: triggers.error, data: asPage(triggers.data) }}
        columns={columns}
        rowKey={(row) => row.id ?? ''}
        rowActions={(row) => (
          <span className="inline-flex items-center gap-1">
            <Button
              variant="ghost"
              size="sm"
              onClick={() => setEventsOf(row)}
              data-testid={`trigger-events-${row.id}`}
            >
              <HistoryIcon />
              {t('orchestration.triggers.detail.tabs.events')}
            </Button>
            {row.type === 'webhook' && (
              <Button
                variant="ghost"
                size="sm"
                onClick={() => setWebhookOf(row)}
                data-testid={`trigger-webhook-${row.id}`}
              >
                <WebhookIcon />
                {t('orchestration.triggers.detail.tabs.webhook')}
              </Button>
            )}
            <Can permission="/run/create" resource={resource} mode="disable">
              <Button
                variant="ghost"
                size="sm"
                disabled={toggle.isPending}
                onClick={() => toggle.mutate(row)}
                data-testid={`trigger-toggle-${row.id}`}
              >
                <PowerIcon />
                {t(
                  row.enabled === false ? 'orchestration.triggers.enable' : 'orchestration.triggers.disable',
                )}
              </Button>
            </Can>
            <Can permission="/run/create" resource={resource} mode="disable">
              <Button
                variant="ghost"
                size="sm"
                disabled={remove.isPending}
                onClick={() => remove.mutate(row)}
                aria-label={t('orchestration.triggers.delete')}
                data-testid={`trigger-delete-${row.id}`}
              >
                <TrashIcon />
              </Button>
            </Can>
          </span>
        )}
        defaultSort={{ columnId: 'name', direction: 'asc' }}
        pagination={{ mode: 'client', size: 20 }}
        primaryAction={{
          label: t('orchestration.triggers.create'),
          icon: ZapIcon,
          onClick: () => setCreating(true),
          permission: '/run/create',
          resource,
        }}
        empty={{
          title: t('orchestration.triggers.empty'),
          description: t('orchestration.triggers.emptyHelp'),
        }}
        testId="project-triggers"
      />

      <Dialog open={creating} onOpenChange={setCreating}>
        <DialogContent data-testid="trigger-dialog" className="sm:max-w-2xl">
          <DialogHeader>
            <DialogTitle>{t('orchestration.triggers.createTitle')}</DialogTitle>
            <DialogDescription>{t('orchestration.triggers.createSubtitle')}</DialogDescription>
          </DialogHeader>
          {creating && (
            <ResourceForm
              mode="create"
              schema={triggerSchema(t)}
              fields={triggerFields(t, {
                jobs: jobOptions,
                workflows: workflowOptions,
                buckets: bucketOptions,
                infrastructures: infrastructureOptions,
              })}
              initialValues={triggerDefaults(infrastructureOptions[0]?.value)}
              submitLabel={t('orchestration.triggers.create')}
              onCancel={() => setCreating(false)}
              onCreate={(payload) => create.mutateAsync(payload)}
              testId="trigger-form"
            />
          )}
        </DialogContent>
      </Dialog>

      <Dialog open={revealed !== null} onOpenChange={(open) => !open && setRevealed(null)}>
        <DialogContent data-testid="trigger-secret-dialog" className="sm:max-w-2xl">
          <DialogHeader>
            <DialogTitle>
              {t('orchestration.triggers.webhook.revealTitle', { name: revealed?.name ?? '' })}
            </DialogTitle>
            <DialogDescription>{t('orchestration.triggers.webhook.once')}</DialogDescription>
          </DialogHeader>
          {revealed && <WebhookDetail trigger={revealed} secret={revealed.secret} />}
          <div className="flex justify-end">
            <Button onClick={() => setRevealed(null)} data-testid="trigger-secret-done">
              {t('orchestration.triggers.webhook.done')}
            </Button>
          </div>
        </DialogContent>
      </Dialog>

      <Dialog open={webhookOf !== null} onOpenChange={(open) => !open && setWebhookOf(null)}>
        <DialogContent data-testid="trigger-webhook-dialog" className="sm:max-w-2xl">
          <DialogHeader>
            <DialogTitle>{t('orchestration.triggers.webhook.title')}</DialogTitle>
            <DialogDescription>{t('orchestration.triggers.webhook.description')}</DialogDescription>
          </DialogHeader>
          {webhookOf && <WebhookDetail trigger={webhookOf} />}
          {webhookOf && (
            <div className="flex items-center justify-between gap-3 border-t border-border pt-3">
              <p className="text-xs text-muted-foreground">
                {t('orchestration.triggers.webhook.rotateHint')}
              </p>
              <Can permission="/run/create" resource={resource} mode="disable">
                <Button
                  variant="outline"
                  disabled={rotate.isPending}
                  onClick={() => rotate.mutate(webhookOf)}
                  data-testid="trigger-rotate"
                >
                  <KeyRoundIcon />
                  {t('orchestration.triggers.webhook.rotate')}
                </Button>
              </Can>
            </div>
          )}
        </DialogContent>
      </Dialog>

      <Dialog open={eventsOf !== null} onOpenChange={(open) => !open && setEventsOf(null)}>
        <DialogContent data-testid="trigger-events-dialog" className="sm:max-w-3xl">
          <DialogHeader>
            <DialogTitle>{t('orchestration.triggers.events.title')}</DialogTitle>
            <DialogDescription>{t('orchestration.triggers.events.description')}</DialogDescription>
          </DialogHeader>
          {eventsOf && <TriggerEvents tenantId={tenantId} projectId={projectId} trigger={eventsOf} />}
        </DialogContent>
      </Dialog>
    </>
  );
}

/** L'URL, la règle de signature et l'exemple d'un webhook ; le secret seulement s'il vient d'être émis. */
function WebhookDetail({ trigger, secret }: { trigger: ContractTrigger; secret?: string | undefined }) {
  const { t } = useTranslation();
  if (trigger.type !== 'webhook')
    return <p className="text-sm text-muted-foreground">{t('orchestration.triggers.webhook.notWebhook')}</p>;
  const url = triggerHookUrl(trigger);
  return (
    <div className="space-y-3 text-sm" data-testid="trigger-webhook-detail">
      <div className="space-y-1">
        <p className="text-xs font-medium text-muted-foreground">{t('orchestration.triggers.webhook.url')}</p>
        <CopyValue value={url} label={t('orchestration.triggers.webhook.url')} testId="trigger-webhook-url" />
      </div>
      {secret !== undefined && (
        <div
          className="space-y-1 rounded-md border border-warning bg-warning-subtle p-3"
          data-testid="trigger-secret"
        >
          <p className="text-xs font-medium text-foreground">{t('orchestration.triggers.webhook.secret')}</p>
          {secret ? (
            <CopyValue value={secret} label={t('orchestration.triggers.webhook.copySecret')} />
          ) : (
            <p className="text-xs text-muted-foreground">{t('orchestration.triggers.webhook.noSecret')}</p>
          )}
        </div>
      )}
      <div className="space-y-1">
        <p className="text-xs font-medium text-muted-foreground">
          {t('orchestration.triggers.webhook.signature')}
        </p>
        <p className="text-xs text-muted-foreground">{t('orchestration.triggers.webhook.signatureHelp')}</p>
      </div>
      <CodeBlock code={webhookCurl(url)} label={t('orchestration.triggers.webhook.example')} wrap />
    </div>
  );
}

function TriggerEvents({
  tenantId,
  projectId,
  trigger,
}: {
  tenantId: string;
  projectId: string;
  trigger: ContractTrigger;
}) {
  const { t, i18n } = useTranslation();
  const events = useQuery(triggerEventsQuery(tenantId, trigger.id ?? ''));
  const now = new Date();
  if (!events.isPending && !events.error && (events.data ?? []).length === 0) {
    return (
      <ResourceState
        kind="empty"
        title={t('orchestration.triggers.events.empty')}
        description={t('orchestration.triggers.events.emptyHelp')}
      />
    );
  }
  const columns: ListColumn<ContractTriggerEvent>[] = [
    {
      id: 'at',
      header: t('orchestration.triggers.events.at'),
      sortValue: (row) => row.created ?? '',
      cell: (row) => (
        <span className="text-muted-foreground">
          {row.created ? formatRelative(new Date(row.created), now, i18n.language) : '—'}
        </span>
      ),
    },
    {
      id: 'status',
      header: t('orchestration.triggers.events.status'),
      sortValue: (row) => row.status ?? '',
      cell: (row) => (
        <span className="inline-flex items-center gap-2">
          <StatusBadge status={eventStatus(row.status)} />
          <span className="text-2xs text-muted-foreground">
            {t(`orchestration.triggers.events.statuses.${row.status ?? 'pending'}`, {
              defaultValue: row.status ?? '',
            })}
          </span>
        </span>
      ),
    },
    {
      id: 'key',
      header: t('orchestration.triggers.events.key'),
      sortValue: (row) => row.event_key ?? '',
      cell: (row) => <span className="font-mono text-2xs break-all">{row.event_key}</span>,
    },
    {
      id: 'run',
      header: t('orchestration.triggers.events.run'),
      sortValue: (row) => row.run_id ?? '',
      cell: (row) =>
        row.run_id ? (
          <EntityRef
            tenantId={tenantId}
            kind={trigger.target_kind === 'workflow' ? 'workflowRun' : 'jobRun'}
            id={row.run_id}
            scope={{ projectId, jobId: trigger.target_id, workflowId: trigger.target_id }}
          />
        ) : (
          <span className="text-2xs text-muted-foreground">{row.detail ?? '—'}</span>
        ),
    },
  ];
  return (
    <ResourceListPage<ContractTriggerEvent>
      title={trigger.name ?? ''}
      state={{ isPending: events.isPending, error: events.error, data: asPage(events.data) }}
      columns={columns}
      rowKey={(row) => row.event_key ?? ''}
      defaultSort={{ columnId: 'at', direction: 'desc' }}
      pagination={{ mode: 'client', size: 10 }}
      testId="trigger-events"
    />
  );
}
