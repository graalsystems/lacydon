// SPDX-License-Identifier: Apache-2.0
import type { ApiError } from '@graal/api';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link, useNavigate } from '@tanstack/react-router';
import type { TFunction } from 'i18next';
import { CheckCircle2Icon, DatabaseIcon, InfoIcon, TriangleAlertIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { z } from 'zod';
import type { ContractGraphDetail } from '@/api/contract';
import { graphsQuery, identitiesQuery, infrastructuresQuery, jobQuery, projectQuery } from '@/api/queries';
import {
  classifyError,
  errorDetail,
  FormFields,
  PageHeader,
  ResourceState,
  visibleFields,
  Wizard,
  type FieldErrors,
  type FieldOption,
  type FormApi,
  type FormValues,
  type WizardStep,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { ToggleGroup, ToggleGroupItem } from '@/components/ui/toggle-group';
import { graphDag, type GraphDagOutcome } from '@/features/editor/graph-dag';
import { usableInfrastructures } from '@/features/runs/infrastructure-choice';
import { cn } from '@/lib/utils';
import { WorkloadIcon } from '@/components/ui/tech-icon';
import { createJob } from './job-api';
import {
  allJobDefaults,
  fromJob,
  JOB_TYPE_GROUPS,
  JOB_TYPE_REGISTRY,
  jobAdvancedFields,
  jobAdvancedSchema,
  jobBasicsFields,
  jobBasicsSchema,
  jobScheduleFields,
  jobScheduleSchema,
  LOWCODE_DAG_KEY,
  SAS_PASSWORD_TO_REENTER,
  sqoopConnectionOf,
  toJobPayload,
  type JobTypeCatalogs,
} from './job-types';
import {
  beamIssues,
  bindingIssues,
  bindingServerErrors,
  bindingsText,
  connectionBindingsField,
  displayValue,
  listedFieldErrors,
  SECRET_MASK,
  sqoopIssues,
  useAssessConnections,
  useBindableConnections,
  useProjectConnections,
  useJobCatalogs,
  useSqoopConnections,
} from './job-type-options';
import { isJobType, JOB_TYPES, type JobType } from './types';

/** Préremplissage par l'URL : `?type=lowcode&graph=gph_x` (éditeur) ou `?from=job_x` (« Dupliquer »). */
export type JobWizardPrefill = { type?: JobType; graph?: string; from?: string };

/**
 * Assistant de création de job — route `/$tenant/projects/$projectId/jobs/new`, brief
 * `docs/porting/registre-types-de-job.md` §5-§7 (revue du 27/09 : CW-04, C11 tâche 6).
 *
 * Le legacy (`new/job/job-new.component.*`, 2 384 lignes) mêlait les champs de tous les types dans
 * un seul formulaire plat. Ici : `Wizard` (Type → Définition → Options → Planification → Avancé →
 * Récapitulatif) sur le registre `JOB_TYPE_REGISTRY` — l'étape Options ne rend que les champs du
 * type choisi, validés par son schéma zod.
 *
 * Trois choses que le legacy ne faisait pas :
 *   - un type non prouvé (registre §0) est sélectionnable mais marqué « bientôt », et son 501
 *     `feature_disabled` s'affiche « fonction indisponible » (pattern `Wizard`), pas en erreur ;
 *   - un job low-code porte le **DAG** du graphe (`LowCodeOptions.definition`, un objet au
 *     contrat), converti par `toDag` et vérifié AVANT l'envoi — plus l'identifiant du graphe,
 *     que le gabarit `low-code.yaml.ftl` aurait recopié tel quel vers `/code` ;
 *   - un job planifié nomme son infrastructure (`CronSchedule.infrastructure_id`), sans quoi ses
 *     runs partiraient en 400 `MISSING_PARAMETER`.
 */
export function JobWizardPage({
  tenantId,
  projectId,
  prefill,
}: {
  tenantId: string;
  projectId: string;
  prefill: JobWizardPrefill;
}) {
  const { t } = useTranslation();
  const project = useQuery(projectQuery(tenantId, projectId));
  const source = useQuery({ ...jobQuery(tenantId, prefill.from ?? ''), enabled: Boolean(prefill.from) });
  const graphs = useQuery(graphsQuery(tenantId));
  const infrastructures = useQuery(infrastructuresQuery(tenantId));

  // Les valeurs initiales se lisent une fois (`Wizard`) : on attend ce qui les préremplit.
  if (
    (prefill.from && source.isPending) ||
    (prefill.graph && graphs.isPending) ||
    infrastructures.isPending
  ) {
    return <ResourceState kind="loading" rows={6} />;
  }
  if (prefill.from && source.error) {
    return (
      <ResourceState
        kind={classifyError(source.error)}
        detail={errorDetail(source.error)}
        error={source.error}
      />
    );
  }

  const graph = (graphs.data?.items ?? []).find((item) => item.id === prefill.graph);
  const initial: FormValues = {
    ...allJobDefaults(),
    type: prefill.type ?? 'python',
    ...(prefill.graph ? { type: 'lowcode', definition: prefill.graph, name: slug(graph?.name ?? '') } : {}),
    ...(source.data ? fromJob(source.data as Record<string, unknown>) : {}),
  };
  // Une seule infrastructure utilisable : elle est implicite pour un job planifié, comme pour
  // « Exécuter » (`decideInfrastructure`). Plusieurs : l'utilisateur choisit à l'étape Planification.
  const usable = usableInfrastructures(infrastructures.data);
  if (usable.length === 1 && !initial['infrastructureId']) initial['infrastructureId'] = usable[0]!.id;
  const notice = source.data
    ? [
        t('jobs.wizard.duplicateOf', { name: source.data.name ?? prefill.from ?? '' }),
        // Le mot de passe git de l'original est scellé pour LUI : jamais repris, à ressaisir.
        ...(initial[SAS_PASSWORD_TO_REENTER] === true ? [t('jobs.wizard.reenterGitPassword')] : []),
      ].join(' ')
    : graph
      ? t('jobs.wizard.prefilledFromGraph', { graph: graph.name ?? graph.id ?? '' })
      : undefined;

  return (
    <div className="mx-auto max-w-4xl space-y-6 px-6 py-5">
      <PageHeader
        title={t('jobs.wizard.title')}
        description={
          project.data?.name
            ? t('jobs.wizard.subtitle', { project: project.data.name })
            : t('jobs.wizard.subtitle', { context: 'unnamed' })
        }
      />
      {notice && (
        <p
          className="flex items-center gap-2 rounded-lg border bg-surface-1 px-3 py-2 text-control text-muted-foreground"
          data-testid="job-wizard-prefill"
        >
          <InfoIcon className="size-3.5 shrink-0" aria-hidden />
          {notice}
        </p>
      )}
      <JobWizard tenantId={tenantId} projectId={projectId} initialValues={initial} />
    </div>
  );
}

function JobWizard({
  tenantId,
  projectId,
  initialValues,
}: {
  tenantId: string;
  projectId: string;
  initialValues: FormValues;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const graphs = useQuery(graphsQuery(tenantId));
  const infrastructures = useQuery(infrastructuresQuery(tenantId));
  const identities = useQuery(identitiesQuery(tenantId));
  // Connexions d'un job Sqoop : chargées par l'étape Options de ce type seulement (`useSqoopConnections`).
  const { catalogs, libraryOptions } = useJobCatalogs(tenantId, { archive: initialValues['sasArchive'] });
  // ADR 0109 : les connexions liables du projet (bases, http, s3), pour tous les types.
  const bindable = useBindableConnections(tenantId, projectId);
  const infrastructureOptions: FieldOption[] = usableInfrastructures(infrastructures.data).map((item) => ({
    value: item.id,
    label: item.detail ? `${item.name} · ${item.detail}` : item.name,
  }));
  const identityOptions: FieldOption[] = (identities.data ?? [])
    .filter((item): item is typeof item & { id: string } => Boolean(item.id) && item.locked !== true)
    .map((item) => ({ value: item.id, label: item.name ?? item.id }));
  /**
   * `GET /graphs` rend des `Graph` complets (`metadata.flow` compris : `select *` du dépôt R2DBC,
   * lu, pas mesuré en live) — le DAG se calcule donc sans requête de plus.
   */
  const dagFor = (graphId: unknown): GraphDagOutcome | undefined => {
    const graph = (graphs.data?.items ?? []).find((item) => item.id === graphId);
    return graph ? graphDag(graph as ContractGraphDetail) : undefined;
  };

  const create = useMutation({
    mutationFn: (values: FormValues) => {
      const outcome = values['type'] === 'lowcode' ? dagFor(values['definition']) : undefined;
      const dag = outcome?.kind === 'ready' ? { [LOWCODE_DAG_KEY]: outcome.dag } : {};
      return createJob(projectId, toJobPayload(projectId, { ...values, ...dag }));
    },
    onSuccess: async (job) => {
      toast.success(t('jobs.wizard.created', { name: job.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: [tenantId, 'project', projectId, 'jobs'] });
      await navigate({
        to: job.id
          ? `/${tenantId}/projects/${projectId}/jobs/${job.id}`
          : `/${tenantId}/projects/${projectId}/jobs`,
      });
    },
  });

  const optionsSchema = z.custom<FormValues>().superRefine((values, context) => {
    const type: JobType = isJobType(values['type']) ? values['type'] : 'python';
    const result = JOB_TYPE_REGISTRY[type].schema.safeParse(values);
    if (!result.success) {
      for (const issue of result.error.issues)
        context.addIssue({ code: 'custom', path: issue.path, message: issue.message });
    }
    if (type === 'lowcode' && typeof values['definition'] === 'string' && values['definition'] !== '') {
      const problem = dagProblem(t, dagFor(values['definition']));
      if (problem) context.addIssue({ code: 'custom', path: ['definition'], message: problem });
    }
    // Sqoop clé en main (ADR 0071) : la connexion du projet exclut --connect, --username et
    // password_env ; sans elle, --connect est requis. Mêmes refus que le backend (400), avant l'envoi.
    if (type === 'apachesqoop') {
      for (const { path, message } of sqoopIssues(t, values))
        context.addIssue({ code: 'custom', path: [path], message });
    }
    // Beam (§3.22) : jar en Java ; en Python, un fichier relatif à /workspace OU un module. Mêmes refus que
    // `JobManager.checkBeamLanguage` (400), avant l'envoi.
    if (type === 'beam') {
      for (const { path, message } of beamIssues(t, values))
        context.addIssue({ code: 'custom', path: [path], message });
    }
    // Connexions liées (ADR 0109) : mêmes refus que `ConnectionBindingRules` (400 JOB_INVALID), avant l'envoi.
    for (const { path, message } of bindingIssues(t, values, bindable.connections))
      context.addIssue({ code: 'custom', path: [path], message });
  });

  const steps: WizardStep[] = [
    {
      id: 'type',
      label: t('jobs.wizard.steps.type'),
      description: t('jobs.wizard.steps.typeHelp'),
      schema: z.object({ type: z.custom<JobType>(isJobType, 'required') }),
      render: (form) => <TypePicker form={form} />,
    },
    {
      id: 'basics',
      label: t('jobs.wizard.steps.basics'),
      description: t('jobs.wizard.steps.basicsHelp'),
      schema: jobBasicsSchema,
      fields: jobBasicsFields(t),
    },
    {
      id: 'options',
      label: t('jobs.wizard.steps.options'),
      description: t('jobs.wizard.steps.optionsHelp'),
      schema: optionsSchema,
      render: (form) => (
        <OptionsStep
          form={form}
          catalogs={catalogs}
          tenantId={tenantId}
          projectId={projectId}
          dagFor={dagFor}
          bindable={bindable.options}
        />
      ),
    },
    {
      id: 'schedule',
      label: t('jobs.wizard.steps.schedule'),
      description: t('jobs.wizard.steps.scheduleHelp'),
      schema: jobScheduleSchema,
      fields: jobScheduleFields(t, infrastructureOptions),
    },
    {
      id: 'advanced',
      label: t('jobs.wizard.steps.advanced'),
      description: t('jobs.wizard.steps.advancedHelp'),
      schema: jobAdvancedSchema,
      fields: jobAdvancedFields(t, identityOptions, libraryOptions),
    },
    {
      id: 'review',
      label: t('jobs.wizard.steps.review'),
      description: t('jobs.wizard.steps.reviewHelp'),
      schema: z.object({}),
      render: (form) => (
        <Review
          form={form}
          catalogs={catalogs}
          tenantId={tenantId}
          projectId={projectId}
          infrastructures={infrastructureOptions}
          libraries={libraryOptions}
          bindable={bindable.options}
        />
      ),
    },
  ];

  return (
    <Wizard
      steps={steps}
      initialValues={initialValues}
      onSubmit={(values) => create.mutateAsync(values)}
      submitLabel={t('jobs.wizard.create')}
      onCancel={() => void navigate({ to: `/${tenantId}/projects/${projectId}/jobs` })}
      permission={{ permission: '/job/create', resource: { type: 'project', id: projectId } }}
      mapServerError={(error) => ({ fields: serverFieldErrors(t, error) })}
      testId="job-wizard"
    />
  );
}

/** 409 : le nom est pris dans ce projet. Sinon, la convention `errors` du backend si elle est là. */
function serverFieldErrors(t: TFunction, error: ApiError): FieldErrors {
  if (error.status === 409) return { name: t('jobs.wizard.alreadyExists') };
  const bindings = bindingServerErrors(error);
  return Object.keys(bindings).length > 0 ? bindings : listedFieldErrors(error);
}

/** Message d'un graphe dont on ne peut pas tirer de DAG ; `undefined` s'il est prêt. */
function dagProblem(t: TFunction, outcome: GraphDagOutcome | undefined): string | undefined {
  if (!outcome) return t('jobs.wizard.graphUnknown');
  if (outcome.kind === 'incomplete')
    return t('jobs.wizard.dagIncomplete', { problem: t(`editor.problems.${outcome.problem}`) });
  if (outcome.kind === 'invalid')
    return t('jobs.wizard.dagInvalid', {
      node: outcome.error.nodeId,
      reason: t(`editor.dagProblems.${outcome.error.reason}`, { detail: outcome.error.detail }),
    });
  return undefined;
}

const slug = (value: string) =>
  value
    .normalize('NFD')
    .replace(/[̀-ͯ]/gu, '')
    .toLowerCase()
    .replace(/[^a-z0-9]+/gu, '-')
    .replace(/^-+|-+$/gu, '')
    .slice(0, 63);

/**
 * Étape 1 — la roue de sélection, en cinq groupes. Un seul type à la fois : chaque groupe est un
 * `ToggleGroup` (flèches du clavier, `aria-checked`) dont la valeur est le type courant s'il en
 * fait partie. Un type non prouvé porte le badge « bientôt » : sélectionnable, mais annoncé.
 */
function TypePicker({ form }: { form: FormApi }) {
  const { t } = useTranslation();
  const current = isJobType(form.values['type']) ? form.values['type'] : undefined;
  return (
    <div className="space-y-4" data-testid="job-type-picker">
      {JOB_TYPE_GROUPS.map((group) => {
        const types = JOB_TYPES.filter((type) => JOB_TYPE_REGISTRY[type].group === group);
        return (
          <section key={group} className="space-y-2" aria-labelledby={`job-type-group-${group}`}>
            <h3 id={`job-type-group-${group}`} className="text-2xs text-subtle-foreground">
              {t(`jobs.wizard.groups.${group}`)}
            </h3>
            <ToggleGroup
              type="single"
              variant="outline"
              spacing={2}
              value={current && types.includes(current) ? current : ''}
              onValueChange={(value) => {
                if (isJobType(value)) form.setValue('type', value);
              }}
              className="grid w-full grid-cols-1 items-stretch gap-2 sm:grid-cols-2 lg:grid-cols-3"
              aria-label={t(`jobs.wizard.groups.${group}`)}
            >
              {types.map((type) => {
                const descriptor = JOB_TYPE_REGISTRY[type];
                return (
                  <ToggleGroupItem
                    key={type}
                    value={type}
                    data-testid={`job-type-${type}`}
                    className={cn(
                      'h-full w-full items-start justify-start gap-2.5 rounded-lg px-3 py-2.5 text-left whitespace-normal',
                      'data-[state=on]:border-signal-text data-[state=on]:bg-surface-2',
                    )}
                  >
                    <WorkloadIcon
                      kind="job"
                      type={type}
                      fallback={descriptor.icon}
                      className="mt-0.5 size-4 text-muted-foreground"
                    />
                    <span className="min-w-0 flex-1 space-y-0.5">
                      <span className="flex items-center gap-2">
                        <span className="text-control font-medium text-foreground">
                          {t(`jobTypes.${type}`)}
                        </span>
                        {!descriptor.proven && (
                          <Badge
                            variant="outline"
                            className="text-2xs text-warning-text"
                            data-testid={`job-type-${type}-soon`}
                          >
                            {t('jobs.wizard.soon')}
                          </Badge>
                        )}
                      </span>
                      <span className="block text-2xs font-normal text-muted-foreground">
                        {t(`jobs.typeHelp.${type}`)}
                      </span>
                    </span>
                  </ToggleGroupItem>
                );
              })}
            </ToggleGroup>
          </section>
        );
      })}
    </div>
  );
}

/** Bandeau d'un type non prouvé : neutre, pas un avertissement rouge — c'est un état annoncé. */
function SoonNotice({ type }: { type: JobType }) {
  const { t } = useTranslation();
  return (
    <p
      className="flex items-start gap-2 rounded-lg border bg-surface-1 px-3 py-2 text-control text-muted-foreground"
      data-testid="job-wizard-soon"
    >
      <InfoIcon className="mt-0.5 size-3.5 shrink-0" aria-hidden />
      {t('jobs.wizard.soonHint', { type: t(`jobTypes.${type}`) })}
    </p>
  );
}

/** Étape 3 — les champs du type choisi, et seulement eux (plus l'état du DAG pour un low-code). */
function OptionsStep({
  form,
  catalogs,
  tenantId,
  projectId,
  dagFor,
  bindable,
}: {
  form: FormApi;
  catalogs: JobTypeCatalogs;
  tenantId: string;
  projectId: string;
  dagFor: (graphId: unknown) => GraphDagOutcome | undefined;
  bindable: FieldOption[];
}) {
  const { t } = useTranslation();
  const type: JobType = isJobType(form.values['type']) ? form.values['type'] : 'python';
  const descriptor = JOB_TYPE_REGISTRY[type];
  const connections = useSqoopConnections(tenantId, projectId, type);
  const assess = useAssessConnections(tenantId, projectId, type);
  const projectConnections = useProjectConnections(tenantId, projectId, type === 'dlt');
  return (
    <div className="space-y-4" data-testid={`job-options-${type}`}>
      {!descriptor.proven && <SoonNotice type={type} />}
      <FormFields
        fields={[
          ...descriptor.fields(t, { ...catalogs, connections, ...assess, projectConnections }),
          // Tous les types (ADR 0109 : le conteneur principal de chaque job ordinaire reçoit ses liaisons).
          connectionBindingsField(t, bindable),
        ]}
        form={form}
      />
      {type === 'lowcode' && <DagStatus form={form} tenantId={tenantId} dagFor={dagFor} />}
      {type === 'apachesqoop' && <SqoopConnectionNotice form={form} connections={connections} />}
    </div>
  );
}

/** Une connexion choisie : d'où viennent --connect, --username et le mot de passe. */
function SqoopConnectionNotice({ form, connections }: { form: FormApi; connections: FieldOption[] }) {
  const { t } = useTranslation();
  const chosen = sqoopConnectionOf(form.values);
  if (!chosen) return null;
  const name = connections.find((option) => option.value === chosen)?.label.split(' · ')[0] ?? chosen;
  return (
    <p
      className="flex items-start gap-2 rounded-lg border bg-surface-1 px-3 py-2 text-control text-muted-foreground"
      data-testid="job-wizard-sqoop-connection"
    >
      <DatabaseIcon className="mt-0.5 size-3.5 shrink-0" aria-hidden />
      {t('jobs.wizard.sqoop.connectionNotice', { name })}
    </p>
  );
}

function DagStatus({
  form,
  tenantId,
  dagFor,
}: {
  form: FormApi;
  tenantId: string;
  dagFor: (graphId: unknown) => GraphDagOutcome | undefined;
}) {
  const { t } = useTranslation();
  const graphId = typeof form.values['definition'] === 'string' ? form.values['definition'] : '';
  const outcome = graphId ? dagFor(graphId) : undefined;
  const problem = graphId ? dagProblem(t, outcome) : undefined;
  const editorHref: string = graphId ? `/${tenantId}/editor/${graphId}` : `/${tenantId}/editor`;
  return (
    <div
      className="flex flex-wrap items-center gap-x-3 gap-y-1 rounded-lg border bg-surface-1 px-3 py-2 text-control"
      data-testid="job-wizard-dag"
      data-state={!graphId ? 'empty' : problem ? 'invalid' : 'ready'}
    >
      {graphId && outcome?.kind === 'ready' && (
        <span className="inline-flex items-center gap-1.5 text-success-text">
          <CheckCircle2Icon className="size-3.5" aria-hidden />
          {t('jobs.wizard.dagReady', { count: outcome.dag.tasks.length })}
        </span>
      )}
      {graphId && problem && (
        <span className="inline-flex items-center gap-1.5 text-warning-text">
          <TriangleAlertIcon className="size-3.5" aria-hidden />
          {problem}
        </span>
      )}
      <span className="text-2xs text-muted-foreground">{t('jobs.wizard.dagFrozen')}</span>
      <Link to={editorHref} className="ml-auto text-2xs text-primary-text underline-offset-2 hover:underline">
        {graphId ? t('jobs.wizard.openGraph') : t('jobs.wizard.openEditor')}
      </Link>
    </div>
  );
}

/** Étape 6 — ce qui partira : le type, les champs renseignés de chaque étape, la planification. */
function Review({
  form,
  catalogs,
  tenantId,
  projectId,
  infrastructures,
  libraries,
  bindable,
}: {
  form: FormApi;
  catalogs: JobTypeCatalogs;
  tenantId: string;
  projectId: string;
  infrastructures: FieldOption[];
  libraries: FieldOption[];
  bindable: FieldOption[];
}) {
  const { t } = useTranslation();
  const type: JobType = isJobType(form.values['type']) ? form.values['type'] : 'python';
  const descriptor = JOB_TYPE_REGISTRY[type];
  const connections = useSqoopConnections(tenantId, projectId, type);
  const assess = useAssessConnections(tenantId, projectId, type);
  const projectConnections = useProjectConnections(tenantId, projectId, type === 'dlt');
  const fields = [
    ...jobBasicsFields(t),
    ...descriptor.fields(t, { ...catalogs, connections, ...assess, projectConnections }),
    ...jobScheduleFields(t, infrastructures),
    ...jobAdvancedFields(t, [], libraries),
  ];
  const rows = visibleFields(fields, form.values)
    .map((field) => ({
      label: field.label,
      // Un secret (mot de passe git d'un projet SAS) ne se relit jamais, même au récapitulatif.
      value:
        field.kind === 'secret'
          ? displayValue(form.values[field.name], undefined) === ''
            ? ''
            : SECRET_MASK
          : displayValue(form.values[field.name], field.options),
    }))
    .filter((row) => row.value !== '');
  const bindings = bindingsText(t, form.values, bindable);
  if (bindings) rows.push({ label: t('connectionBindings.field'), value: bindings });

  return (
    <div className="space-y-3">
      {!descriptor.proven && <SoonNotice type={type} />}
      <dl className="grid gap-2 rounded-xl border bg-surface-1 p-4 text-control" data-testid="job-review">
        <div className="flex items-baseline justify-between gap-4">
          <dt className="text-muted-foreground">{t('jobs.wizard.review.type')}</dt>
          <dd className="text-right text-foreground">{t(`jobTypes.${type}`)}</dd>
        </div>
        {rows.map((row) => (
          <div key={row.label} className="flex items-baseline justify-between gap-4">
            <dt className="text-muted-foreground">{row.label}</dt>
            <dd className="min-w-0 truncate text-right font-mono text-xs text-foreground">{row.value}</dd>
          </div>
        ))}
      </dl>
    </div>
  );
}
