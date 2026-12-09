// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link, useNavigate } from '@tanstack/react-router';
import { ArrowLeftIcon, LayoutTemplateIcon, WorkflowIcon } from 'lucide-react';
import type { TFunction } from 'i18next';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { createGraph, type ContractGraphDetail } from '@/api/contract';
import { queryKeys } from '@/api/queries';
import {
  classifyError,
  errorDetail,
  PageHeader,
  ResourceForm,
  ResourceListPage,
  ResourceState,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { ToggleGroup, ToggleGroupItem } from '@/components/ui/toggle-group';
import { DagImportError, fromDag } from '../from-dag';
import { toFlow } from '../graph-flow';
import {
  generateTemplate,
  templateHref,
  templateMetadataQuery,
  templatesHref,
  templatesQuery,
  templateVersionsQuery,
  type ContractTemplateSummary,
  type TemplateParameter,
} from './template-api';
import { templateDefaults, templateFields, templateSchema, toTemplateValues } from './template-forms';

/**
 * « Partir d'un gabarit » (#54, 2026-10-06) : la galerie de gabarits low-code livrée avec graal-api
 * (`GET /templates`), le détail d'un gabarit (versions, description, paramètres), et son rendu
 * (`POST /renders/{name}/versions/{version}`) ouvert comme NOUVEAU graphe dans l'éditeur.
 *
 * Le rendu est un DAG du moteur ; le canevas range un `metadata.flow`. `fromDag` fait le pont (et
 * `toDag(fromDag(dag))` rend le même DAG, `from-dag.test.ts`) : le graphe créé s'exporte, se
 * vérifie et se lance comme un graphe dessiné à la main.
 *
 * Droits : lire la galerie = `/lowcode/read` (le pattern de liste affiche le 403) ; rendre =
 * `/lowcode/execute` (le formulaire est gardé : un Tenant Member voit les paramètres, pas le bouton).
 * Interpréteur coupé : 501 → « fonction indisponible », sans rouge.
 */
const tenantResource = (tenantId: string) => ({ type: 'tenant', id: tenantId });

export function TemplateGalleryPage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const templates = useQuery(templatesQuery(tenantId));
  const items = templates.data ?? [];
  const graphsHref: string = `/${tenantId}/editor`;
  const columns: ListColumn<ContractTemplateSummary>[] = [
    {
      id: 'name',
      header: t('gallery.columns.name'),
      sortValue: (row) => row.name,
      cell: (row) => (
        <span className="inline-flex items-center gap-2">
          <LayoutTemplateIcon className="size-3.5 shrink-0 text-muted-foreground" aria-hidden />
          <span className="font-mono text-xs text-foreground">{row.name}</span>
        </span>
      ),
    },
    {
      id: 'description',
      header: t('gallery.columns.description'),
      cell: (row) => <span className="line-clamp-2 text-muted-foreground">{row.description ?? '—'}</span>,
    },
    {
      id: 'version',
      header: t('gallery.columns.latest'),
      align: 'end',
      sortValue: (row) => row.latest_version ?? '',
      cell: (row) => (
        <span className="font-mono text-2xs text-muted-foreground">{row.latest_version ?? '—'}</span>
      ),
    },
  ];
  return (
    <ResourceListPage<ContractTemplateSummary>
      title={t('gallery.title')}
      description={t('gallery.subtitle')}
      state={{
        isPending: templates.isPending,
        error: templates.error,
        data: templates.data
          ? { items, total: items.length, page: 0, size: items.length, pages: 1 }
          : undefined,
      }}
      columns={columns}
      rowKey={(row) => row.name}
      rowHref={(row) => templateHref(tenantId, row.name)}
      search={{
        placeholder: t('gallery.searchPlaceholder'),
        text: (row) => `${row.name} ${row.description ?? ''}`,
      }}
      defaultSort={{ columnId: 'name', direction: 'asc' }}
      pagination={{ mode: 'client', size: 20 }}
      secondaryActions={
        <Button variant="ghost" size="sm" asChild>
          <Link to={graphsHref} data-testid="gallery-back">
            <ArrowLeftIcon />
            {t('gallery.backToGraphs')}
          </Link>
        </Button>
      }
      empty={{ title: t('gallery.empty.title'), description: t('gallery.empty.description') }}
      testId="templates-list"
    />
  );
}

/** Le type d'un paramètre, en pastille (`string`, `array`…) : il dit ce que le champ attend. */
function TypeBadge({ type }: { type: string | undefined }) {
  return (
    <Badge variant="secondary" className="font-mono">
      {type ?? '—'}
    </Badge>
  );
}

function Parameters({ parameters }: { parameters: TemplateParameter[] }) {
  const { t } = useTranslation();
  return (
    <section className="space-y-2" data-testid="template-parameters">
      <h2 className="text-caption text-muted-foreground uppercase">
        {t('gallery.detail.parameters', { count: parameters.length })}
      </h2>
      <dl className="divide-y rounded-xl border bg-surface-1 text-control">
        {parameters.map((parameter) => (
          <div key={parameter.name} className="grid gap-1 px-3 py-2 sm:grid-cols-[12rem_1fr]">
            <dt className="flex items-center gap-2">
              <span className="font-mono text-xs text-foreground">{parameter.name}</span>
              <TypeBadge type={parameter.type} />
            </dt>
            <dd className="text-muted-foreground">{parameter.description ?? '—'}</dd>
          </div>
        ))}
      </dl>
    </section>
  );
}

/**
 * Un DAG rendu qu'on ne sait pas ouvrir n'est pas une erreur d'API : il se dit ici, en nommant la
 * tâche. Les refus de l'API (403, 400, 501) passent par le bandeau du formulaire (pattern).
 */
function importFailure(t: TFunction, error: DagImportError): string {
  return t('gallery.detail.importFailed', {
    task: error.taskId || '—',
    reason: t(`gallery.importProblems.${error.reason}`, { detail: error.detail }),
  });
}

export function TemplateDetailPage({
  tenantId,
  name,
  version,
  onVersionChange,
}: {
  tenantId: string;
  name: string;
  version: string | undefined;
  onVersionChange: (version: string) => void;
}) {
  const { t } = useTranslation();
  const versions = useQuery(templateVersionsQuery(tenantId, name));
  // Sans version dans l'URL : la plus récente (le backend les rend dans l'ordre de leurs segments).
  const selected = version ?? versions.data?.[versions.data.length - 1];
  const metadata = useQuery({
    ...templateMetadataQuery(tenantId, name, selected ?? ''),
    enabled: Boolean(selected),
  });

  if (versions.isPending || (selected && metadata.isPending))
    return <ResourceState kind="loading" rows={6} />;
  const failure = versions.error ?? metadata.error;
  if (failure)
    return <ResourceState kind={classifyError(failure)} detail={errorDetail(failure)} error={failure} />;
  if (!selected || !metadata.data) return <ResourceState kind="not-found" />;

  const parameters = metadata.data.parameters ?? [];
  return (
    <div className="mx-auto max-w-4xl space-y-6 px-6 py-5" data-testid="template-detail">
      <PageHeader
        title={<span className="font-mono">{name}</span>}
        description={metadata.data.description ?? t('gallery.subtitle')}
        meta={
          <div className="flex items-center gap-2">
            <span className="text-caption text-muted-foreground uppercase">
              {t('gallery.detail.version')}
            </span>
            <ToggleGroup
              type="single"
              size="sm"
              variant="outline"
              value={selected}
              onValueChange={(next) => next && onVersionChange(next)}
              aria-label={t('gallery.detail.version')}
              data-testid="template-versions"
            >
              {(versions.data ?? []).map((item) => (
                <ToggleGroupItem
                  key={item}
                  value={item}
                  className="font-mono text-2xs"
                  data-testid={`template-version-${item}`}
                >
                  {item}
                </ToggleGroupItem>
              ))}
            </ToggleGroup>
          </div>
        }
        actions={
          <Button variant="ghost" asChild>
            <Link to={templatesHref(tenantId)} data-testid="template-back">
              <ArrowLeftIcon />
              {t('gallery.title')}
            </Link>
          </Button>
        }
      />
      <Parameters parameters={parameters} />
      {/* `key` : changer de version repart des exemples de CETTE version. */}
      <RenderForm key={selected} tenantId={tenantId} name={name} version={selected} parameters={parameters} />
    </div>
  );
}

function RenderForm({
  tenantId,
  name,
  version,
  parameters,
}: {
  tenantId: string;
  name: string;
  version: string;
  parameters: TemplateParameter[];
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const open = useMutation({
    mutationFn: async (payload: { graphName: string; values: Record<string, unknown> }) => {
      const dag = await generateTemplate(name, version, payload.values);
      const { nodes, edges } = fromDag(dag);
      return createGraph({
        name: payload.graphName,
        type: 'lowcode',
        version: '0.1',
        description: t('gallery.detail.graphDescription', { template: name, version }),
        metadata: {
          flow: toFlow(nodes, edges),
          compatible_framework: { pyspark: true, pandas: true },
          // D'où vient le graphe : relu par personne, gardé pour qui ouvrira `metadata`.
          template: { name, version },
        },
      } satisfies ContractGraphDetail);
    },
    onSuccess: async (graph) => {
      toast.success(t('gallery.detail.opened', { name: graph.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: queryKeys.graphs(tenantId) });
      const editorHref: string = `/${tenantId}/editor/${graph.id ?? ''}`;
      if (graph.id) await navigate({ to: editorHref });
    },
    // Un refus de l'API (403, 400 `TEMPLATE_INVALID_VALUES`, 501) s'affiche dans le bandeau du
    // formulaire (pattern) ; un DAG qu'on ne sait pas ouvrir n'est pas une erreur d'API : il se dit ici.
    onError: (error) => {
      if (error instanceof DagImportError) toast.error(importFailure(t, error));
    },
  });

  return (
    <section className="space-y-3">
      <h2 className="text-caption text-muted-foreground uppercase">{t('gallery.detail.formTitle')}</h2>
      <ResourceForm
        mode="create"
        schema={templateSchema(t, parameters)}
        fields={templateFields(t, parameters)}
        initialValues={templateDefaults(name, parameters)}
        toPayload={(values) => ({
          graphName: String(values['graphName'] ?? '').trim(),
          values: toTemplateValues(parameters, values),
        })}
        onCreate={(payload) =>
          open.mutateAsync(payload as { graphName: string; values: Record<string, unknown> })
        }
        submitLabel={t('gallery.detail.submit')}
        permission={{ permission: '/lowcode/execute', resource: tenantResource(tenantId) }}
        footer={
          <span className="inline-flex items-center gap-1.5 text-2xs text-muted-foreground">
            <WorkflowIcon className="size-3" aria-hidden />
            {t('gallery.detail.footer')}
          </span>
        }
        testId="template-form"
      />
    </section>
  );
}
