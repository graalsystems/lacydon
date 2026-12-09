// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQueries, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { CircleCheckIcon, CircleXIcon, PlugZapIcon, PlusIcon } from 'lucide-react';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { projectsQuery } from '@/api/queries';
import {
  asPage,
  Can,
  PageHeader,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  type DetailTab,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Spinner } from '@/components/ui/spinner';
import { DeleteAction } from '@/features/access/delete-action';
import { UsageMeter } from '@/features/admin/shared/usage-meter';
import { DefinitionList, DefinitionRow } from '@/features/data/definition';
import { aiHref, asDetailTab, type DetailTabId, type LlmTab } from '../ai-href';
import {
  budgetFields,
  budgetSchema,
  budgetValuesOf,
  modelDefaults,
  modelFields,
  modelSchema,
  modelValuesOf,
  providerDefaults,
  providerFields,
  providerSchema,
  providerValuesOf,
  toBudgetPayload,
  toModelEdit,
  toModelPayload,
  toProviderEdit,
  toProviderPayload,
} from '../ai-forms';
import { AiProblem, aiProblemText } from '../ai-problem';
import { Count, FilterSelect, Mono, PiiNotice, usePartialEdit, When } from '../ai-ui';
import {
  checkLlmProvider,
  createLlmModel,
  createLlmProvider,
  deleteLlmBudget,
  deleteLlmModel,
  deleteLlmProvider,
  llmBudgetQuery,
  llmBudgetsQuery,
  llmKeys,
  llmModelQuery,
  llmModelsQuery,
  llmProviderQuery,
  llmProvidersQuery,
  llmUsagesQuery,
  saveLlmBudget,
  updateLlmModel,
  updateLlmProvider,
  type LlmBudgetInput,
  type LlmBudgetView,
  type LlmModel,
  type LlmModelInput,
  type LlmProvider,
  type LlmProviderCheck,
  type LlmProviderInput,
  type LlmUsage,
} from './llm-api';
import { EntityRef } from '@/features/references/entity-ref';

/**
 * Passerelle LLM (lot L08, ADR 0080 §2–3) : Administration → « Passerelle LLM ». Trois onglets —
 * Modèles (fournisseurs compatibles OpenAI et alias de modèles, test de connexion), Budgets (par
 * projet, avec la consommation de la fenêtre courante), Journal des appels (métadonnées seulement).
 * Tout exige `/llm/admin` sur le locataire, comme le backend ; un membre sans ce droit voit l'état
 * « accès refusé » de la page, pas un onglet à moitié vide.
 */
const guard = (tenantId: string) => ({
  permission: '/llm/admin',
  resource: { type: 'tenant', id: tenantId },
});

export function LlmGatewayPage({
  tenantId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  tab: LlmTab;
  onTabChange: (tab: LlmTab) => void;
}) {
  const { t } = useTranslation();
  const tabs: DetailTab[] = [
    { id: 'models', label: t('ai.llm.tabs.models'), content: () => <ModelsTab tenantId={tenantId} /> },
    { id: 'budgets', label: t('ai.llm.tabs.budgets'), content: () => <BudgetsTab tenantId={tenantId} /> },
    { id: 'usages', label: t('ai.llm.tabs.usages'), content: () => <UsagesTab tenantId={tenantId} /> },
  ];
  return (
    <ResourceDetailPage
      title={t('ai.llm.title')}
      description={t('ai.llm.subtitle')}
      meta={<PiiNotice />}
      state={{ isPending: false, found: true }}
      permission={guard(tenantId)}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(next === 'budgets' || next === 'usages' ? next : 'models')}
      testId="llm-gateway"
    />
  );
}

function ProviderBadges({ provider }: { provider: LlmProvider }) {
  const { t } = useTranslation();
  return (
    <span className="inline-flex flex-wrap items-center gap-1">
      {provider.platform && <Badge variant="agent">{t('ai.common.platform')}</Badge>}
      {provider.enabled === false && <Badge variant="secondary">{t('ai.common.disabled')}</Badge>}
    </span>
  );
}

function ModelsTab({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const providers = useQuery(llmProvidersQuery(tenantId));
  const models = useQuery(llmModelsQuery(tenantId));
  const providerName = (id: string) => providers.data?.find((provider) => provider.id === id)?.name ?? id;

  const providerColumns: ListColumn<LlmProvider>[] = [
    {
      id: 'name',
      header: t('ai.llm.providers.columns.name'),
      sortValue: (provider) => provider.name,
      cell: (provider) => (
        <span className="inline-flex items-center gap-2">
          <span className="font-medium text-foreground">{provider.name}</span>
          <ProviderBadges provider={provider} />
        </span>
      ),
    },
    {
      id: 'kind',
      header: t('ai.llm.providers.columns.kind'),
      cell: (provider) => t(`ai.llm.providers.kinds.${provider.kind}`),
    },
    {
      id: 'url',
      header: t('ai.llm.providers.columns.baseUrl'),
      cell: (provider) => <Mono>{provider.base_url}</Mono>,
    },
    {
      id: 'key',
      header: t('ai.llm.providers.columns.apiKey'),
      cell: (provider) =>
        provider.has_api_key ? (
          t('ai.llm.providers.keySealed')
        ) : (
          <span className="text-muted-foreground">—</span>
        ),
    },
  ];
  const modelColumns: ListColumn<LlmModel>[] = [
    {
      id: 'name',
      header: t('ai.llm.models.columns.name'),
      sortValue: (model) => model.name,
      cell: (model) => (
        <span className="inline-flex items-center gap-2">
          <span className="font-mono text-xs text-foreground">{model.name}</span>
          {model.platform && <Badge variant="agent">{t('ai.common.platform')}</Badge>}
          {model.enabled === false && <Badge variant="secondary">{t('ai.common.disabled')}</Badge>}
        </span>
      ),
    },
    {
      id: 'capability',
      header: t('ai.llm.models.columns.capability'),
      sortValue: (model) => model.capability,
      cell: (model) => (
        <Badge variant={model.capability === 'chat' ? 'info' : 'secondary'}>
          {t(`ai.llm.models.capabilities.${model.capability}`)}
        </Badge>
      ),
    },
    {
      id: 'provider',
      header: t('ai.llm.models.columns.provider'),
      cell: (model) => providerName(model.provider_id),
    },
    {
      id: 'upstream',
      header: t('ai.llm.models.columns.upstreamModel'),
      cell: (model) => <Mono>{model.upstream_model}</Mono>,
    },
    {
      id: 'context',
      header: t('ai.llm.models.columns.contextWindow'),
      align: 'end',
      cell: (model) => <Count value={model.context_window} />,
    },
  ];
  return (
    <div className="-mx-6 -mt-5 space-y-2">
      <ResourceListPage<LlmProvider>
        title={t('ai.llm.providers.title')}
        description={t('ai.llm.providers.subtitle')}
        state={{ isPending: providers.isPending, error: providers.error, data: asPage(providers.data) }}
        columns={providerColumns}
        rowKey={(provider) => provider.id}
        rowHref={(provider) => aiHref.provider(tenantId, provider.id)}
        primaryAction={{
          label: t('ai.llm.providers.new'),
          icon: PlusIcon,
          to: aiHref.newProvider(tenantId),
          ...guard(tenantId),
        }}
        empty={{
          title: t('ai.llm.providers.empty.title'),
          description: t('ai.llm.providers.empty.description'),
        }}
        testId="llm-providers"
      />
      <ResourceListPage<LlmModel>
        title={t('ai.llm.models.title')}
        description={t('ai.llm.models.subtitle')}
        state={{ isPending: models.isPending, error: models.error, data: asPage(models.data) }}
        columns={modelColumns}
        rowKey={(model) => model.id}
        rowHref={(model) => aiHref.model(tenantId, model.id)}
        search={{
          placeholder: t('ai.llm.models.searchPlaceholder'),
          text: (model) => `${model.name} ${model.upstream_model} ${providerName(model.provider_id)}`,
        }}
        filters={[
          {
            id: 'capability',
            label: t('ai.llm.models.columns.capability'),
            options: (['chat', 'embedding'] as const).map((value) => ({
              value,
              label: t(`ai.llm.models.capabilities.${value}`),
            })),
            match: (model, value) => model.capability === value,
          },
        ]}
        primaryAction={{
          label: t('ai.llm.models.new'),
          icon: PlusIcon,
          to: aiHref.newModel(tenantId),
          ...guard(tenantId),
        }}
        empty={{ title: t('ai.llm.models.empty.title'), description: t('ai.llm.models.empty.description') }}
        testId="llm-models"
      />
    </div>
  );
}

type BudgetRow = { projectId: string; name: string; view: LlmBudgetView | undefined; written: boolean };

/**
 * Budgets : un par projet. `GET /llm/budgets` ne rend que ceux qui sont ÉCRITS ; la vue de chaque
 * projet (`GET /llm/budgets/{id}`) donne le défaut de la plateforme et la consommation de la fenêtre.
 */
function BudgetsTab({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const projects = useQuery(projectsQuery(tenantId));
  const written = useQuery(llmBudgetsQuery(tenantId));
  const ids = (projects.data?.items ?? [])
    .map((project) => project.id)
    .filter((id): id is string => Boolean(id));
  const views = useQueries({ queries: ids.map((id) => llmBudgetQuery(tenantId, id)) });
  const rows: BudgetRow[] | undefined =
    projects.data && written.data
      ? ids.map((id, index) => ({
          projectId: id,
          name: projects.data.items.find((project) => project.id === id)?.name ?? id,
          view: views[index]?.data,
          written: written.data.some((budget) => budget.project_id === id),
        }))
      : undefined;
  const columns: ListColumn<BudgetRow>[] = [
    {
      id: 'project',
      header: t('ai.llm.budgets.columns.project'),
      sortValue: (row) => row.name,
      cell: (row) => <span className="font-medium text-foreground">{row.name}</span>,
    },
    {
      id: 'kind',
      header: t('ai.llm.budgets.columns.kind'),
      cell: (row) =>
        row.written ? (
          <Badge variant="info">{t('ai.llm.budgets.written')}</Badge>
        ) : (
          <Badge variant="secondary">{t('ai.llm.budgets.platformDefault')}</Badge>
        ),
    },
    {
      id: 'period',
      header: t('ai.llm.budgets.columns.period'),
      cell: (row) => (row.view ? t(`ai.llm.budgets.periods.${row.view.period}`) : '—'),
    },
    {
      id: 'consumption',
      header: t('ai.llm.budgets.columns.consumption'),
      cell: (row) =>
        row.view ? (
          <UsageMeter
            current={(row.view.consumption?.used ?? 0) + (row.view.consumption?.reserved ?? 0)}
            limit={row.view.token_limit}
            label={t('ai.llm.budgets.meterLabel', { project: row.name })}
            unit={t('ai.common.tokensUnit')}
            testId={`llm-budget-meter-${row.projectId}`}
          />
        ) : (
          <Spinner className="text-muted-foreground" />
        ),
    },
    {
      id: 'masking',
      header: t('ai.llm.budgets.columns.piiMasking'),
      cell: (row) =>
        row.view ? (row.view.pii_masking === false ? t('ai.common.no') : t('ai.common.yes')) : '—',
    },
  ];
  return (
    <div className="-mx-6 -mt-5">
      <ResourceListPage<BudgetRow>
        title={t('ai.llm.budgets.title')}
        description={t('ai.llm.budgets.subtitle', {
          when: new Intl.DateTimeFormat(i18n.language, { timeStyle: 'short' }).format(new Date()),
        })}
        state={{
          isPending: projects.isPending || written.isPending,
          error: projects.error ?? written.error,
          data: asPage(rows),
        }}
        columns={columns}
        rowKey={(row) => row.projectId}
        rowHref={(row) => aiHref.budget(tenantId, row.projectId)}
        search={{ placeholder: t('ai.llm.budgets.searchPlaceholder'), text: (row) => row.name }}
        empty={{ title: t('ai.llm.budgets.empty.title'), description: t('ai.llm.budgets.empty.description') }}
        testId="llm-budgets"
      />
    </div>
  );
}

const SINCE = ['1d', '7d', '30d'] as const;
type Since = (typeof SINCE)[number];
const sinceIso = (since: Since, now: Date) =>
  new Date(now.getTime() - { '1d': 1, '7d': 7, '30d': 30 }[since] * 86_400_000).toISOString();

/** Journal des appels : modèle, jetons, latence, statut, éléments masqués, appelant — jamais de contenu. */
export function UsagesTab({ tenantId, projectId }: { tenantId: string; projectId?: string }) {
  const { t } = useTranslation();
  const projects = useQuery(projectsQuery(tenantId));
  const [project, setProject] = useState<string>(projectId ?? 'all');
  const [since, setSince] = useState<Since>('7d');
  // L'instant de référence est figé au choix de la période : la clé de cache ne bouge pas à chaque rendu.
  const [anchor] = useState(() => new Date());
  const filter = useMemo(
    () => ({
      projectId: project === 'all' ? undefined : project,
      since: sinceIso(since, anchor),
      limit: 200,
    }),
    [project, since, anchor],
  );
  const usages = useQuery(llmUsagesQuery(tenantId, filter));
  const projectName = (id: string) => projects.data?.items.find((item) => item.id === id)?.name ?? id;
  const columns: ListColumn<LlmUsage>[] = [
    {
      id: 'when',
      header: t('ai.llm.usages.columns.when'),
      className: 'whitespace-nowrap',
      sortValue: (usage) => usage.created ?? '',
      cell: (usage) => <When value={usage.created} />,
    },
    {
      id: 'model',
      header: t('ai.llm.usages.columns.model'),
      sortValue: (usage) => usage.model,
      cell: (usage) => (
        <span className="inline-flex flex-col">
          <Mono>{usage.model}</Mono>
          <span className="font-mono text-2xs text-muted-foreground">{usage.operation}</span>
        </span>
      ),
    },
    ...(projectId
      ? []
      : [
          {
            id: 'project',
            header: t('ai.llm.usages.columns.project'),
            sortValue: (usage: LlmUsage) => projectName(usage.project_id),
            cell: (usage: LlmUsage) => projectName(usage.project_id),
          },
        ]),
    {
      id: 'caller',
      header: t('ai.llm.usages.columns.caller'),
      cell: (usage) => (
        <span className="inline-flex flex-col">
          <EntityRef tenantId={tenantId} kind="principal" id={usage.principal_id} />
          <span className="text-2xs text-muted-foreground">
            {usage.key_id
              ? t('ai.llm.usages.viaKey')
              : t(`ai.llm.usages.principal.${usage.principal_type === 'client' ? 'client' : 'user'}`)}
          </span>
        </span>
      ),
    },
    {
      id: 'tokens',
      header: t('ai.llm.usages.columns.tokens'),
      align: 'end',
      sortValue: (usage) => usage.total_tokens ?? 0,
      cell: (usage) => (
        <span className="inline-flex flex-col items-end">
          <Count value={usage.total_tokens} />
          <span className="font-mono text-2xs text-muted-foreground">
            {t('ai.llm.usages.split', {
              prompt: usage.prompt_tokens ?? 0,
              completion: usage.completion_tokens ?? 0,
            })}
          </span>
        </span>
      ),
    },
    {
      id: 'latency',
      header: t('ai.llm.usages.columns.latency'),
      align: 'end',
      sortValue: (usage) => usage.latency_ms ?? 0,
      cell: (usage) => (
        <span className="font-mono text-xs">
          {usage.latency_ms === undefined ? '—' : t('ai.llm.usages.ms', { value: usage.latency_ms })}
        </span>
      ),
    },
    {
      id: 'pii',
      header: t('ai.llm.usages.columns.piiMasked'),
      align: 'end',
      sortValue: (usage) => usage.pii_masked ?? 0,
      cell: (usage) =>
        usage.pii_masked ? (
          <Badge variant="agent">{t('ai.llm.usages.masked', { count: usage.pii_masked })}</Badge>
        ) : (
          <span className="text-muted-foreground">0</span>
        ),
    },
    {
      id: 'status',
      header: t('ai.llm.usages.columns.status'),
      align: 'end',
      sortValue: (usage) => usage.status,
      cell: (usage) => (
        <Badge variant={usage.status < 400 ? 'success' : usage.status === 429 ? 'warning' : 'destructive'}>
          <span className="font-mono">{usage.status}</span>
          {usage.error_code ? <span className="font-mono">{usage.error_code}</span> : null}
        </Badge>
      ),
    },
  ];
  const projectOptions = [
    { value: 'all', label: t('ai.llm.usages.allProjects') },
    ...(projects.data?.items ?? [])
      .filter((item): item is typeof item & { id: string } => Boolean(item.id))
      .map((item) => ({ value: item.id, label: item.name ?? item.id })),
  ];
  return (
    <div className="-mx-6 -mt-5">
      <ResourceListPage<LlmUsage>
        title={t('ai.llm.usages.title')}
        description={t('ai.llm.usages.subtitle')}
        meta={<PiiNotice />}
        state={{ isPending: usages.isPending, error: usages.error, data: asPage(usages.data) }}
        columns={columns}
        rowKey={(usage) => usage.id}
        serverFilters={
          <>
            {!projectId && (
              <FilterSelect
                label={t('ai.llm.usages.columns.project')}
                value={project}
                options={projectOptions}
                onChange={setProject}
                testId="llm-usages-filter-project"
              />
            )}
            <FilterSelect
              label={t('ai.llm.usages.period')}
              value={since}
              options={SINCE.map((value) => ({ value, label: t(`ai.llm.usages.since.${value}`) }))}
              onChange={(value) => setSince(SINCE.find((item) => item === value) ?? '7d')}
              testId="llm-usages-filter-since"
            />
          </>
        }
        search={{
          placeholder: t('ai.llm.usages.searchPlaceholder'),
          text: (usage) =>
            `${usage.model} ${usage.operation} ${usage.principal_id ?? ''} ${usage.error_code ?? ''}`,
        }}
        defaultSort={{ columnId: 'when', direction: 'desc' }}
        pagination={{ mode: 'client', size: 25 }}
        empty={{ title: t('ai.llm.usages.empty.title'), description: t('ai.llm.usages.empty.description') }}
        testId="llm-usages"
      />
    </div>
  );
}

// --- fournisseurs -----------------------------------------------------------------------------

export function ProviderCreatePage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('ai.llm.providers.newTitle')} description={t('ai.llm.providers.newSubtitle')} />
      <ResourceForm
        mode="create"
        schema={providerSchema(t)}
        fields={providerFields(t, 'create')}
        initialValues={providerDefaults()}
        toPayload={toProviderPayload}
        onCreate={async (payload) => {
          const created = await createLlmProvider(payload as LlmProviderInput);
          toast.success(t('ai.llm.providers.created', { name: created.name }));
          await queryClient.invalidateQueries({ queryKey: llmKeys.providers(tenantId) });
          await navigate({ to: aiHref.provider(tenantId, created.id) });
        }}
        onCancel={() => void navigate({ to: aiHref.llm(tenantId) })}
        permission={guard(tenantId)}
        testId="llm-provider-form"
      />
    </div>
  );
}

function ProviderCheck({ providerId }: { providerId: string }) {
  const { t } = useTranslation();
  const [result, setResult] = useState<LlmProviderCheck | undefined>();
  const check = useMutation({ mutationFn: () => checkLlmProvider(providerId), onSuccess: setResult });
  return (
    <section className="space-y-3 rounded-xl border bg-surface-1 p-4" data-testid="llm-provider-check">
      <div className="flex items-center justify-between gap-3">
        <div className="space-y-1">
          <h2 className="text-sm font-medium text-foreground">{t('ai.llm.providers.check.title')}</h2>
          <p className="text-2xs text-muted-foreground">{t('ai.llm.providers.check.hint')}</p>
        </div>
        <Button
          variant="outline"
          onClick={() => check.mutate()}
          disabled={check.isPending}
          data-testid="llm-provider-check-run"
        >
          {check.isPending ? <Spinner /> : <PlugZapIcon />}
          {t('ai.llm.providers.check.run')}
        </Button>
      </div>
      {check.error && <AiProblem error={check.error} />}
      {result && (
        <div
          role="status"
          className="space-y-2"
          data-testid="llm-provider-check-result"
          data-reachable={result.reachable ? 'true' : 'false'}
        >
          <p className="inline-flex items-center gap-2 text-control">
            {result.reachable ? (
              <CircleCheckIcon className="size-4 text-success" aria-hidden />
            ) : (
              <CircleXIcon className="size-4 text-danger" aria-hidden />
            )}
            {result.reachable
              ? t('ai.llm.providers.check.reachable', { count: result.models?.length ?? 0 })
              : t('ai.llm.providers.check.unreachable')}
          </p>
          {result.error && <p className="font-mono text-2xs break-all text-danger-text">{result.error}</p>}
          {(result.models?.length ?? 0) > 0 && (
            <ul className="flex flex-wrap gap-1.5">
              {result.models?.map((model) => (
                <li
                  key={model}
                  className="rounded-md bg-surface-2 px-1.5 py-0.5 font-mono text-2xs text-muted-foreground"
                >
                  {model}
                </li>
              ))}
            </ul>
          )}
        </div>
      )}
    </section>
  );
}

export function ProviderDetailPage({
  tenantId,
  providerId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  providerId: string;
  tab: DetailTabId;
  onTabChange: (tab: DetailTabId) => void;
}) {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const provider = useQuery(llmProviderQuery(tenantId, providerId));
  const data = provider.data;
  const edit = usePartialEdit(
    (values) => (data ? toProviderEdit(data, values) : {}),
    async (partial) => {
      await updateLlmProvider(providerId, partial as LlmProviderInput);
      toast.success(t('ai.common.saved'));
      await queryClient.invalidateQueries({ queryKey: llmKeys.providers(tenantId) });
    },
  );
  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('ai.common.tabs.summary'),
      content: () =>
        data ? (
          <div className="space-y-5">
            <DefinitionList testId="llm-provider-summary">
              <DefinitionRow label={t('ai.llm.providers.fields.kind')}>
                {t(`ai.llm.providers.kinds.${data.kind}`)}
              </DefinitionRow>
              <DefinitionRow label={t('ai.llm.providers.fields.baseUrl')}>
                <Mono>{data.base_url}</Mono>
              </DefinitionRow>
              <DefinitionRow label={t('ai.llm.providers.fields.apiKey')}>
                {data.has_api_key ? t('ai.llm.providers.keySealed') : t('ai.llm.providers.noKey')}
              </DefinitionRow>
              <DefinitionRow label={t('ai.llm.providers.fields.enabled')}>
                {data.enabled === false ? t('ai.common.no') : t('ai.common.yes')}
              </DefinitionRow>
              <DefinitionRow label={t('ai.llm.providers.fields.description')}>
                <span className="text-muted-foreground">{data.description || '—'}</span>
              </DefinitionRow>
              <DefinitionRow label={t('ai.common.updated')}>
                {data.updated
                  ? new Intl.DateTimeFormat(i18n.language, {
                      dateStyle: 'medium',
                      timeStyle: 'short',
                    }).format(new Date(data.updated))
                  : '—'}
              </DefinitionRow>
            </DefinitionList>
            {data.platform && (
              <p
                className="rounded-lg border bg-surface-2 px-3 py-2 text-control text-muted-foreground"
                data-testid="llm-provider-readonly"
              >
                {t('ai.llm.providers.platformReadOnly')}
              </p>
            )}
            <ProviderCheck providerId={providerId} />
          </div>
        ) : null,
    },
    ...(data?.platform
      ? []
      : [
          {
            id: 'definition',
            label: t('ai.common.tabs.definition'),
            ...guard(tenantId),
            content: () =>
              data ? (
                <div className="max-w-3xl">
                  <ResourceForm
                    mode="edit"
                    original={data}
                    schema={providerSchema(t)}
                    fields={providerFields(t, 'edit', data.has_api_key === true)}
                    initialValues={providerValuesOf(data)}
                    toPayload={edit.toPayload}
                    onPatch={edit.onPatch}
                    testId="llm-provider-definition"
                  />
                </div>
              ) : null,
          },
        ]),
  ];
  return (
    <ResourceDetailPage
      title={data?.name ?? providerId}
      description={<span className="font-mono">{providerId}</span>}
      status={data ? <ProviderBadges provider={data} /> : undefined}
      backTo={aiHref.llm(tenantId)}
      backLabel={t('ai.llm.title')}
      state={{
        isPending: provider.isPending,
        error: provider.error,
        found: !provider.isSuccess || Boolean(data?.id),
      }}
      tabs={tabs}
      activeTab={data?.platform ? 'summary' : tab}
      onTabChange={(next) => onTabChange(asDetailTab(next))}
      actions={
        data && !data.platform ? (
          <DeleteAction
            label={t('ai.llm.providers.delete')}
            confirm={t('ai.llm.providers.confirmDelete', { name: data.name })}
            deleted={t('ai.llm.providers.deleted', { name: data.name })}
            {...guard(tenantId)}
            remove={() => deleteLlmProvider(providerId)}
            invalidate={[llmKeys.providers(tenantId), llmKeys.models(tenantId)]}
            backTo={aiHref.llm(tenantId)}
            testId="llm-provider-delete"
          />
        ) : undefined
      }
      testId="llm-provider-detail"
    />
  );
}

// --- modèles ----------------------------------------------------------------------------------

export function ModelCreatePage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const providers = useQuery(llmProvidersQuery(tenantId));
  if (!providers.data)
    return providers.error ? (
      <div className="p-6">
        <AiProblem error={providers.error} />
      </div>
    ) : (
      <Spinner className="m-6" />
    );
  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('ai.llm.models.newTitle')} description={t('ai.llm.models.newSubtitle')} />
      <ResourceForm
        mode="create"
        schema={modelSchema()}
        fields={modelFields(t, providers.data)}
        initialValues={modelDefaults(providers.data[0]?.id ?? '')}
        toPayload={toModelPayload}
        onCreate={async (payload) => {
          const created = await createLlmModel(payload as LlmModelInput);
          toast.success(t('ai.llm.models.created', { name: created.name }));
          await queryClient.invalidateQueries({ queryKey: llmKeys.models(tenantId) });
          await navigate({ to: aiHref.model(tenantId, created.id) });
        }}
        onCancel={() => void navigate({ to: aiHref.llm(tenantId) })}
        permission={guard(tenantId)}
        testId="llm-model-form"
      />
    </div>
  );
}

export function ModelDetailPage({
  tenantId,
  modelId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  modelId: string;
  tab: DetailTabId;
  onTabChange: (tab: DetailTabId) => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const model = useQuery(llmModelQuery(tenantId, modelId));
  const providers = useQuery(llmProvidersQuery(tenantId));
  const data = model.data;
  const edit = usePartialEdit(
    (values) => (data ? toModelEdit(data, values) : {}),
    async (partial) => {
      await updateLlmModel(modelId, partial as LlmModelInput);
      toast.success(t('ai.common.saved'));
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: llmKeys.model(tenantId, modelId) }),
        queryClient.invalidateQueries({ queryKey: llmKeys.models(tenantId) }),
      ]);
    },
  );
  const provider = providers.data?.find((item) => item.id === data?.provider_id);
  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('ai.common.tabs.summary'),
      content: () =>
        data ? (
          <div className="space-y-5">
            <DefinitionList testId="llm-model-summary">
              <DefinitionRow label={t('ai.llm.models.fields.capability')}>
                {t(`ai.llm.models.capabilities.${data.capability}`)}
              </DefinitionRow>
              <DefinitionRow label={t('ai.llm.models.fields.provider')}>
                {provider?.name ?? data.provider_id}
              </DefinitionRow>
              <DefinitionRow label={t('ai.llm.models.fields.upstreamModel')}>
                <Mono>{data.upstream_model}</Mono>
              </DefinitionRow>
              <DefinitionRow label={t('ai.llm.models.fields.contextWindow')}>
                <Count value={data.context_window} />
              </DefinitionRow>
              <DefinitionRow label={t('ai.llm.models.fields.enabled')}>
                {data.enabled === false ? t('ai.common.no') : t('ai.common.yes')}
              </DefinitionRow>
              <DefinitionRow label={t('ai.common.updated')}>
                <When value={data.updated} />
              </DefinitionRow>
            </DefinitionList>
            <p className="text-2xs text-muted-foreground">
              {t('ai.llm.models.usageHint', { name: data.name })}
            </p>
          </div>
        ) : null,
    },
    ...(data?.platform
      ? []
      : [
          {
            id: 'definition',
            label: t('ai.common.tabs.definition'),
            ...guard(tenantId),
            content: () =>
              data && providers.data ? (
                <div className="max-w-3xl">
                  <ResourceForm
                    mode="edit"
                    original={data}
                    schema={modelSchema()}
                    fields={modelFields(t, providers.data)}
                    initialValues={modelValuesOf(data)}
                    toPayload={edit.toPayload}
                    onPatch={edit.onPatch}
                    testId="llm-model-definition"
                  />
                </div>
              ) : null,
          },
        ]),
  ];
  return (
    <ResourceDetailPage
      title={<span className="font-mono">{data?.name ?? modelId}</span>}
      description={<span className="font-mono">{modelId}</span>}
      status={data?.platform ? <Badge variant="agent">{t('ai.common.platform')}</Badge> : undefined}
      backTo={aiHref.llm(tenantId)}
      backLabel={t('ai.llm.title')}
      state={{ isPending: model.isPending, error: model.error, found: !model.isSuccess || Boolean(data?.id) }}
      tabs={tabs}
      activeTab={data?.platform ? 'summary' : tab}
      onTabChange={(next) => onTabChange(asDetailTab(next))}
      actions={
        data && !data.platform ? (
          <DeleteAction
            label={t('ai.llm.models.delete')}
            confirm={t('ai.llm.models.confirmDelete', { name: data.name })}
            deleted={t('ai.llm.models.deleted', { name: data.name })}
            {...guard(tenantId)}
            remove={() => deleteLlmModel(modelId)}
            invalidate={[llmKeys.models(tenantId)]}
            backTo={aiHref.llm(tenantId)}
            testId="llm-model-delete"
          />
        ) : undefined
      }
      testId="llm-model-detail"
    />
  );
}

// --- budget d'un projet -----------------------------------------------------------------------

export function BudgetDetailPage({
  tenantId,
  projectId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  projectId: string;
  tab: DetailTabId;
  onTabChange: (tab: DetailTabId) => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const budget = useQuery(llmBudgetQuery(tenantId, projectId));
  const projects = useQuery(projectsQuery(tenantId));
  const name = projects.data?.items.find((item) => item.id === projectId)?.name ?? projectId;
  const view = budget.data;
  const used = view?.consumption?.used ?? 0;
  const reserved = view?.consumption?.reserved ?? 0;
  // Pas de query dans un `to` de lien (TanStack la prendrait pour du chemin) : retour sur la passerelle.
  const backTo = aiHref.llm(tenantId);
  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('ai.common.tabs.summary'),
      content: () =>
        view ? (
          <div className="max-w-3xl space-y-5">
            <UsageMeter
              current={used + reserved}
              limit={view.token_limit}
              label={t('ai.llm.budgets.meterLabel', { project: name })}
              unit={t('ai.common.tokensUnit')}
              testId="llm-budget-meter"
            />
            <DefinitionList testId="llm-budget-summary">
              <DefinitionRow label={t('ai.llm.budgets.fields.period')}>
                {t(`ai.llm.budgets.periods.${view.period}`)}
              </DefinitionRow>
              <DefinitionRow label={t('ai.llm.budgets.fields.tokenLimit')}>
                <Count value={view.token_limit} />
              </DefinitionRow>
              <DefinitionRow label={t('ai.llm.budgets.used')}>
                <Count value={used} />
              </DefinitionRow>
              <DefinitionRow label={t('ai.llm.budgets.reserved')}>
                <Count value={reserved} />
              </DefinitionRow>
              <DefinitionRow label={t('ai.llm.budgets.remaining')}>
                <Count value={view.consumption?.remaining} />
              </DefinitionRow>
              <DefinitionRow label={t('ai.llm.budgets.fields.piiMasking')}>
                {view.pii_masking === false ? t('ai.common.no') : t('ai.common.yes')}
              </DefinitionRow>
              <DefinitionRow label={t('ai.llm.budgets.windowStart')}>
                <When value={view.consumption?.window_start} />
              </DefinitionRow>
              <DefinitionRow label={t('ai.llm.budgets.windowEnd')}>
                <When value={view.consumption?.window_end} />
              </DefinitionRow>
            </DefinitionList>
            <p className="text-2xs text-muted-foreground">{t('ai.llm.budgets.reservedHint')}</p>
          </div>
        ) : null,
    },
    {
      id: 'definition',
      label: t('ai.common.tabs.definition'),
      ...guard(tenantId),
      content: () =>
        view ? (
          <div className="max-w-3xl">
            <ResourceForm
              key={view.updated ?? 'default'}
              mode="create"
              schema={budgetSchema()}
              fields={budgetFields(t)}
              initialValues={budgetValuesOf(view)}
              toPayload={toBudgetPayload}
              submitLabel={t('ai.llm.budgets.save')}
              onCreate={async (payload) => {
                // PUT au contrat (créer ou remplacer le budget écrit) : l'objet n'a que ces trois champs.
                await saveLlmBudget(projectId, payload as LlmBudgetInput);
                toast.success(t('ai.llm.budgets.saved', { project: name }));
                await Promise.all([
                  queryClient.invalidateQueries({ queryKey: llmKeys.budget(tenantId, projectId) }),
                  queryClient.invalidateQueries({ queryKey: llmKeys.budgets(tenantId) }),
                ]);
              }}
              testId="llm-budget-form"
            />
          </div>
        ) : null,
    },
  ];
  return (
    <ResourceDetailPage
      title={t('ai.llm.budgets.detailTitle', { project: name })}
      description={t('ai.llm.budgets.detailSubtitle')}
      status={
        view ? (
          view.platform_default ? (
            <Badge variant="secondary">{t('ai.llm.budgets.platformDefault')}</Badge>
          ) : (
            <Badge variant="info">{t('ai.llm.budgets.written')}</Badge>
          )
        ) : undefined
      }
      meta={<PiiNotice />}
      backTo={backTo}
      backLabel={t('ai.llm.tabs.budgets')}
      state={{ isPending: budget.isPending, error: budget.error, found: true }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(asDetailTab(next))}
      actions={
        view && !view.platform_default ? (
          <DeleteAction
            label={t('ai.llm.budgets.reset')}
            confirm={t('ai.llm.budgets.confirmReset', { project: name })}
            deleted={t('ai.llm.budgets.resetDone', { project: name })}
            {...guard(tenantId)}
            remove={() => deleteLlmBudget(projectId)}
            invalidate={[llmKeys.budgets(tenantId), llmKeys.budget(tenantId, projectId)]}
            backTo={backTo}
            testId="llm-budget-reset"
          />
        ) : undefined
      }
      testId="llm-budget-detail"
    />
  );
}

/** Toast d'échec traduit pour les gestes sans formulaire (révocation, test). */
export const llmFailure = aiProblemText;

/** Garde des gestes de la passerelle, exportée pour la navigation. */
export const llmGuard = guard;

/** `Can` sur le droit d'administration de la passerelle (bouton « Nouvelle clé » d'un projet). */
export function CanAdminLlm({ projectId, children }: { projectId: string; children: React.ReactElement }) {
  return (
    <Can permission="/llm/admin" resource={{ type: 'project', id: projectId }} mode="disable">
      {children}
    </Can>
  );
}
