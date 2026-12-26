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
import { workflowCreateRule } from '@/features/workflows/workflow-permissions';

/**
 * Reference screen no. 3 bis — **a wizard**. Brief:
 * `docs/porting/wave-1/workflow-list-and-creation.md` (route `/new/workflow`, act 4 of the demo:
 * "I schedule it: every day at 6 a.m.").
 *
 * The legacy trap handled here: `cron_expression` was there a free text field **without any
 * validator** — an invalid cron went to production without a word. Here step 2 cannot be passed
 * as long as the expression is not valid (`validateCron`), and step 3 shows it before sending.
 * Going back loses nothing: `Wizard` has a single values object.
 *
 * "Tasks" step (27/09 review, CW-11): the wizard created workflows without any step.
 * Each task launches a project job (`JobTask`), a script (`ScriptTask`) or a sub-workflow
 * (`WorkflowTask`), waits (`TimeTask`), branches (`ConditionTask`) or makes the run fail (`ErrorTask`), and
 * depends on a previous task or on none — logic in `workflow-tasks.ts`.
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
  // Sub-workflows: the project workflows (the created workflow does not exist yet, nothing to exclude;
  // the server refuses any cycle). A page of 100 is enough for the wizard.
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
          placeholder: 'conso-daily',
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
        permission={workflowCreateRule(tenantId, projectId)}
        testId="workflow-wizard"
      />
    </div>
  );
}

/**
 * One card per task; its fields are `FieldSpec`s rendered by `FormFields` — no control
 * written here. Adding and removing go through `form.setValue`, like any input.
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
