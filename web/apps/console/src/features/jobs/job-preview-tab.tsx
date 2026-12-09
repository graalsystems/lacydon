// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { z } from 'zod';
import {
  classifyError,
  errorDetail,
  ResourceForm,
  ResourceState,
  StatusBadge,
  type FieldSpec,
  type FormValues,
  type RunStatus,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { ResultGrid } from '@/features/data/result-grid';
import {
  createPreview,
  dagTasks,
  PREVIEW_DEFAULT_LIMIT,
  PREVIEW_MAX_LIMIT,
  previewQuery,
  type PreviewStatus,
} from './preview-api';
import { EntityRef } from '@/features/references/entity-ref';

/** Statut d'un aperçu → celui du run éphémère qui le porte (c'est bien un run : `StatusBadge`). */
export const PREVIEW_RUN_STATUS: Record<PreviewStatus, RunStatus> = {
  pending: 'queued',
  running: 'running',
  complete: 'succeeded',
  failed: 'failed',
};

export function previewSchema(taskIds: string[]) {
  return z.object({
    task: z.custom<string>((value) => typeof value === 'string' && taskIds.includes(value), 'required'),
    limit: z.custom<number>(
      (value) =>
        typeof value === 'number' && Number.isInteger(value) && value >= 1 && value <= PREVIEW_MAX_LIMIT,
      'invalid',
    ),
  });
}

export const toPreviewInput = (values: FormValues) => ({
  task: String(values['task'] ?? ''),
  limit: Number(values['limit'] ?? PREVIEW_DEFAULT_LIMIT),
});

/**
 * Panneau « Aperçu » d'un job low-code (lot L07, F2.4) : choisir une étape du DAG
 * (`options.definition.tasks`), lancer (`POST /jobs/{id}/previews`), suivre (relu toutes les 2,5 s),
 * afficher les lignes. Le geste lance un run : gardé comme « Lancer maintenant » (`/job/run`).
 */
export function JobPreviewTab({
  tenantId,
  jobId,
  options,
}: {
  tenantId: string;
  jobId: string;
  options: unknown;
}) {
  const { t } = useTranslation();
  const tasks = dagTasks(options);
  const [previewId, setPreviewId] = useState<string | undefined>();
  const preview = useQuery({
    ...previewQuery(tenantId, jobId, previewId ?? ''),
    enabled: Boolean(previewId),
  });

  if (tasks.length === 0)
    return (
      <ResourceState
        kind="empty"
        title={t('preview.noDefinition.title')}
        description={t('preview.noDefinition.description')}
      />
    );

  const fields: FieldSpec[] = [
    {
      name: 'task',
      kind: 'select',
      label: t('preview.fields.task'),
      required: true,
      options: tasks.map((task) => ({
        value: task.id,
        label: task.type ? `${task.id} — ${task.type}` : task.id,
      })),
    },
    {
      name: 'limit',
      kind: 'number',
      label: t('preview.fields.limit'),
      description: t('preview.fields.limitHelp'),
      required: true,
      min: 1,
      max: PREVIEW_MAX_LIMIT,
    },
  ];

  const data = preview.data;
  const status = data?.status;
  return (
    <div className="space-y-6" data-testid="job-preview">
      <div className="max-w-3xl space-y-4">
        <p className="text-control text-muted-foreground">{t('preview.hint')}</p>
        <ResourceForm
          mode="create"
          schema={previewSchema(tasks.map((task) => task.id))}
          fields={fields}
          initialValues={{ task: tasks.at(-1)?.id ?? '', limit: PREVIEW_DEFAULT_LIMIT }}
          toPayload={toPreviewInput}
          submitLabel={t('preview.run')}
          onCreate={async (payload) => {
            const created = await createPreview(jobId, payload as ReturnType<typeof toPreviewInput>);
            setPreviewId(created.id);
          }}
          permission={{ permission: '/job/run', resource: { type: 'job', id: jobId } }}
          testId="job-preview-form"
        />
      </div>
      {!previewId ? (
        <ResourceState
          kind="empty"
          title={t('preview.idle.title')}
          description={t('preview.idle.description')}
        />
      ) : preview.isPending ? (
        <ResourceState kind="loading" rows={4} />
      ) : preview.error ? (
        <ResourceState
          kind={classifyError(preview.error)}
          detail={errorDetail(preview.error)}
          error={preview.error}
        />
      ) : (
        <div className="space-y-3">
          <div
            className="flex flex-wrap items-center gap-2 text-2xs text-muted-foreground"
            data-testid="job-preview-status"
          >
            {status && <StatusBadge status={PREVIEW_RUN_STATUS[status]} />}
            {data?.run_id && (
              <span>
                {t('preview.runId')}{' '}
                <EntityRef
                  tenantId={tenantId}
                  kind="jobRun"
                  id={data.run_id}
                  scope={{ jobId }}
                  prefer="one"
                />
              </span>
            )}
          </div>
          {status === 'failed' ? (
            <p className="text-control text-danger-text" role="alert">
              {t('preview.failed', { error: data?.error ?? '—' })}
            </p>
          ) : status === 'complete' ? (
            <ResultGrid
              title={t('preview.result', { task: data?.task_id ?? '' })}
              meta={
                <span className="inline-flex items-center gap-2 text-2xs text-muted-foreground">
                  {t('preview.meta', { count: data?.result?.rows?.length ?? 0 })}
                  {data?.result?.truncated && <Badge variant="warning">{t('preview.truncated')}</Badge>}
                </span>
              }
              columns={data?.result?.columns ?? []}
              rows={data?.result?.rows ?? []}
              empty={{ title: t('preview.empty.title'), description: t('preview.empty.description') }}
              testId="job-preview-result"
            />
          ) : (
            <p className="text-control text-muted-foreground">{t('preview.waiting')}</p>
          )}
        </div>
      )}
    </div>
  );
}
