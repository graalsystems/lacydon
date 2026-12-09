// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import type { TFunction } from 'i18next';
import { PlusIcon, Trash2Icon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { z } from 'zod';
import { createWorkflow, type ContractWorkflow } from '@/api/contract';
import { jobsQuery, queryKeys, workflowsQuery } from '@/api/queries';
import {
  FormFields,
  PageHeader,
  validateCron,
  Wizard,
  type FieldOption,
  type FormApi,
  type FormValues,
  type WizardStep,
} from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { isJobType } from '@/features/jobs/types';
import {
  addTask,
  removeTask,
  taskFields,
  taskRows,
  tasksSchema,
  subWorkflowOptions,
  toTasks,
  toWorkflowPayload,
} from './workflow-tasks';

/**
 * Écran de référence n°3 bis — **un assistant**. Brief :
 * `docs/porting/vague-1/workflows-liste-et-nouveau.md` (route `/new/workflow`, acte 4 de la démo :
 * « je le planifie : tous les jours à 6 h »).
 *
 * Le piège du legacy traité ici : `cron_expression` y était un champ texte libre **sans aucun
 * validateur** — un cron invalide partait en production sans un mot. Ici l'étape 2 ne se franchit
 * pas tant que l'expression n'est pas valide (`validateCron`), et l'étape 3 la montre avant envoi.
 * Revenir en arrière ne perd rien : `Wizard` n'a qu'un seul objet de valeurs.
 *
 * Étape « Tâches » (revue du 27/09, CW-11) : l'assistant créait des workflows sans aucune étape.
 * Chaque tâche lance un job du projet (`JobTask`), un script (`ScriptTask`) ou un sous-workflow
 * (`WorkflowTask`), attend (`TimeTask`), branche (`ConditionTask`) ou fait échouer le run (`ErrorTask`), et
 * dépend d'une tâche précédente ou d'aucune — logique dans `workflow-tasks.ts`.
 */
const basicsSchema = z.object({
  name: z.custom<string>(
    (value) => typeof value === 'string' && /^[a-z0-9][a-z0-9-]{1,62}$/u.test(value),
    'invalidName',
  ),
});

const scheduleSchema = z
  .object({ scheduleType: z.unknown(), cronExpression: z.unknown() })
  .refine(
    (values) =>
      values.scheduleType !== 'cron' ||
      (typeof values.cronExpression === 'string' && validateCron(values.cronExpression) === null),
    { path: ['cronExpression'], message: 'invalidCron' },
  );

const reviewSchema = z.object({});

export function WorkflowWizard({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const jobs = useQuery(jobsQuery(tenantId, projectId));
  const jobOptions: FieldOption[] = (jobs.data?.items ?? [])
    .filter((job): job is typeof job & { id: string } => Boolean(job.id))
    .map((job) => ({
      value: job.id,
      label: isJobType(job.options?.type)
        ? `${job.name ?? job.id} · ${t(`jobTypes.${job.options.type}`)}`
        : (job.name ?? job.id),
    }));
  // Sous-workflows : les workflows du projet (le workflow créé n'existe pas encore, rien à exclure ;
  // le serveur refuse tout cycle). Une page de 100 suffit à l'assistant.
  const workflows = useQuery(workflowsQuery(tenantId, projectId, 0, 100));
  const workflowOptions = subWorkflowOptions(workflows.data?.items ?? [], undefined);

  const create = useMutation({
    mutationFn: (input: ContractWorkflow) => createWorkflow(projectId, input),
    onSuccess: async (workflow) => {
      toast.success(t('workflows.created', { name: workflow.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: queryKeys.workflows(tenantId, projectId, 0) });
      await navigate({ to: `/${tenantId}/projects/${projectId}/workflows` });
    },
  });

  const steps: WizardStep[] = [
    {
      id: 'basics',
      label: t('workflows.steps.basics'),
      description: t('workflows.steps.basicsHelp'),
      schema: basicsSchema,
      fields: [
        {
          name: 'name',
          kind: 'text',
          label: t('workflows.fields.name'),
          required: true,
          placeholder: 'conso-quotidien',
        },
        { name: 'description', kind: 'text', label: t('workflows.fields.description') },
      ],
    },
    {
      id: 'tasks',
      label: t('workflows.steps.tasks'),
      description: t('workflows.steps.tasksHelp'),
      schema: tasksSchema(t),
      render: (form: FormApi) => <TasksEditor form={form} jobs={jobOptions} workflows={workflowOptions} />,
    },
    {
      id: 'schedule',
      label: t('workflows.steps.schedule'),
      description: t('workflows.steps.scheduleHelp'),
      schema: scheduleSchema,
      fields: [
        {
          name: 'scheduleType',
          kind: 'select',
          label: t('workflows.fields.scheduleType'),
          required: true,
          options: [
            { value: 'once', label: t('workflows.fields.scheduleOnce') },
            { value: 'cron', label: t('workflows.fields.scheduleCron') },
          ],
        },
        {
          name: 'cronExpression',
          kind: 'cron',
          label: t('workflows.fields.cronExpression'),
          required: true,
          visibleWhen: (values) => values['scheduleType'] === 'cron',
        },
      ],
    },
    {
      id: 'review',
      label: t('workflows.steps.review'),
      description: t('workflows.steps.reviewHelp'),
      schema: reviewSchema,
      render: (form: FormApi) => <Review form={form} />,
    },
  ];

  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('workflows.newTitle')} />
      <Wizard
        steps={steps}
        initialValues={
          {
            name: '',
            description: '',
            scheduleType: 'cron',
            cronExpression: '0 6 * * *',
            ...addTask({}),
          } satisfies FormValues
        }
        onSubmit={(values) => create.mutateAsync(toWorkflowPayload(values))}
        onCancel={() => void navigate({ to: `/${tenantId}/projects/${projectId}/workflows` })}
        permission={{ permission: '/workflow/create', resource: { type: 'project', id: projectId } }}
        testId="workflow-wizard"
      />
    </div>
  );
}

/**
 * Une carte par tâche ; ses champs sont des `FieldSpec` rendus par `FormFields` — aucun contrôle
 * écrit ici. Ajouter et retirer passent par `form.setValue`, comme n'importe quelle saisie.
 */
function TasksEditor({
  form,
  jobs,
  workflows,
}: {
  form: FormApi;
  jobs: FieldOption[];
  workflows: FieldOption[];
}) {
  const { t } = useTranslation();
  const rows = taskRows(form.values);
  const apply = (patch: FormValues) => {
    for (const [key, value] of Object.entries(patch)) form.setValue(key, value);
  };
  const empty = form.errorFor('taskRows');
  return (
    <div className="space-y-3" data-testid="workflow-wizard-tasks">
      {rows.map((row, position) => (
        <section
          key={row}
          className="space-y-3 rounded-xl border bg-surface-1 p-4"
          aria-label={t('workflows.tasks.untitled', { position: position + 1 })}
          data-testid={`workflow-task-${position + 1}`}
        >
          <div className="flex items-center justify-between">
            <span className="text-2xs text-subtle-foreground">
              {t('workflows.tasks.untitled', { position: position + 1 })}
            </span>
            <Button
              type="button"
              variant="ghost"
              size="icon-xs"
              aria-label={t('workflows.tasks.remove')}
              data-testid={`workflow-task-remove-${position + 1}`}
              onClick={() => apply(removeTask(form.values, row))}
            >
              <Trash2Icon />
            </Button>
          </div>
          <FormFields fields={taskFields(t, form.values, row, jobs, workflows)} form={form} />
        </section>
      ))}
      {empty && (
        <p className="text-2xs text-danger-text" role="alert">
          {empty}
        </p>
      )}
      <Button
        type="button"
        variant="outline"
        size="sm"
        data-testid="workflow-task-add"
        onClick={() => apply(addTask(form.values))}
      >
        <PlusIcon />
        {t('workflows.tasks.add')}
      </Button>
    </div>
  );
}

function Review({ form }: { form: FormApi }) {
  const { t } = useTranslation();
  const tasks = toTasks(form.values);
  const rows = [
    { label: t('workflows.fields.name'), value: String(form.values['name'] ?? '') },
    { label: t('workflows.fields.description'), value: String(form.values['description'] ?? '—') },
    {
      label: t('workflows.fields.scheduleType'),
      value:
        form.values['scheduleType'] === 'cron'
          ? t('workflows.fields.scheduleCron')
          : t('workflows.fields.scheduleOnce'),
    },
    ...(form.values['scheduleType'] === 'cron'
      ? [{ label: t('workflows.fields.cronExpression'), value: String(form.values['cronExpression'] ?? '') }]
      : []),
    ...tasks.map((task, position) => ({
      label: t('workflows.tasks.untitled', { position: position + 1 }),
      value: taskSummary(t, task),
    })),
  ];

  return (
    <dl className="grid gap-2 rounded-xl border bg-surface-1 p-4 text-control" data-testid="workflow-review">
      {rows.map((row) => (
        <div key={row.label} className="flex items-baseline justify-between gap-4">
          <dt className="text-muted-foreground">{row.label}</dt>
          <dd className="text-right font-mono text-xs text-foreground">{row.value || '—'}</dd>
        </div>
      ))}
    </dl>
  );
}

function taskSummary(t: TFunction, task: ReturnType<typeof toTasks>[number]): string {
  const kind = t(`workflows.tasks.kinds.${task.type}`);
  const detail =
    task.type === 'job' || task.type === 'workflow'
      ? task.ref
      : task.type === 'condition'
        ? task.expression
        : task.type === 'time'
          ? (task.until ?? t('workflows.tasks.seconds', { count: task.duration_seconds ?? 0 }))
          : task.type === 'error'
            ? (task.message ?? '')
            : '';
  const what = detail ? `${task.name} (${kind}) → ${detail}` : `${task.name} (${kind})`;
  return task.depends?.length ? `${what} · ${t('workflows.tasks.after')} ${task.depends.join(', ')}` : what;
}
