// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { Link, useNavigate } from '@tanstack/react-router';
import {
  Background,
  BackgroundVariant,
  Controls,
  Handle,
  Position,
  ReactFlow,
  type Edge,
  type Node,
  type NodeProps,
} from '@xyflow/react';
import '@xyflow/react/dist/style.css';
import '@/features/design-lab/flow.css';
import { DatabaseIcon, PlayIcon } from 'lucide-react';
import { useMemo, type ComponentType } from 'react';
import { useTranslation } from 'react-i18next';
import {
  asPage,
  classifyError,
  errorDetail,
  PageHeader,
  ResourceListPage,
  ResourceState,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select';
import { formatRelative } from '@/lib/format';
import { cn } from '@/lib/utils';
import { ServerSearch } from '../server-search';
import {
  lineageDatasetsQuery,
  lineageGraphQuery,
  lineageHref,
  MAX_DEPTH,
  type ColumnLineage,
  type LineageDataset,
  type LineageNode,
} from './lineage-api';
import { datasetLabel, layoutLineage, lineageCounts, parseNodeId } from './lineage-layout';
import { QualityBadge } from './quality-badge';

/** Lien vers le graphe d'un jeu (`/$tenant/lineage/graph?namespace&name`). */
export function LineageGraphLink({
  tenantId,
  namespace,
  name,
  children,
  className,
  testId,
}: {
  tenantId: string;
  namespace: string;
  name: string;
  children: React.ReactNode;
  className?: string;
  testId?: string;
}) {
  return (
    <Link
      to="/$tenant/lineage/graph"
      params={{ tenant: tenantId }}
      search={{ namespace, name }}
      className={cn('text-signal-text underline underline-offset-4 hover:text-foreground', className)}
      {...(testId ? { 'data-testid': testId } : {})}
    >
      {children}
    </Link>
  );
}

/**
 * Lignage — les jeux de données connus (lot L07, F5.5) : `GET /lineage/datasets?search`. La
 * recherche part au SERVEUR (namespace, nom ou champ) ; la liste est ensuite paginée en mémoire.
 */
export function LineageDatasetsPage({
  tenantId,
  search,
  onSearch,
}: {
  tenantId: string;
  search: string;
  onSearch: (search: string) => void;
}) {
  const { t, i18n } = useTranslation();
  const datasets = useQuery(lineageDatasetsQuery(tenantId, search));
  const now = new Date();
  const columns: ListColumn<LineageDataset>[] = [
    {
      id: 'dataset',
      header: t('lineage.columns.dataset'),
      sortValue: (dataset) => dataset.name ?? '',
      cell: (dataset) =>
        dataset.namespace && dataset.name ? (
          <LineageGraphLink
            tenantId={tenantId}
            namespace={dataset.namespace}
            name={dataset.name}
            className="inline-flex items-center gap-1.5 font-mono text-xs no-underline hover:underline"
          >
            <DatabaseIcon className="size-3.5 text-muted-foreground" aria-hidden />
            {dataset.name}
          </LineageGraphLink>
        ) : (
          <span className="font-mono text-xs">{dataset.name ?? '—'}</span>
        ),
    },
    {
      id: 'namespace',
      header: t('lineage.columns.namespace'),
      sortValue: (dataset) => dataset.namespace ?? '',
      cell: (dataset) => (
        <span className="font-mono text-2xs text-muted-foreground">{dataset.namespace}</span>
      ),
    },
    {
      id: 'fields',
      header: t('lineage.columns.fields'),
      sortValue: (dataset) => dataset.fields?.length ?? 0,
      cell: (dataset) => (
        <span className="text-muted-foreground">
          {t('lineage.fieldsCount', { count: dataset.fields?.length ?? 0 })}
        </span>
      ),
    },
    {
      id: 'quality',
      header: t('lineage.columns.quality'),
      sortValue: (dataset) => dataset.quality_status ?? '',
      cell: (dataset) => <QualityBadge status={dataset.quality_status} />,
    },
    {
      id: 'lastSeen',
      header: t('lineage.columns.lastSeen'),
      align: 'end',
      className: 'whitespace-nowrap',
      sortValue: (dataset) => dataset.last_seen ?? '',
      cell: (dataset) => (
        <span className="text-muted-foreground">
          {dataset.last_seen ? formatRelative(new Date(dataset.last_seen), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];
  return (
    <ResourceListPage<LineageDataset>
      title={t('lineage.title')}
      description={t('lineage.subtitle', { tenant: tenantId })}
      state={{ isPending: datasets.isPending, error: datasets.error, data: asPage(datasets.data) }}
      columns={columns}
      rowKey={(dataset) => `${dataset.namespace ?? ''}|${dataset.name ?? ''}`}
      serverFilters={
        <ServerSearch
          value={search}
          onSearch={onSearch}
          placeholder={t('lineage.searchPlaceholder')}
          submitLabel={t('catalogSearch.submit')}
          clearLabel={t('catalogSearch.clear')}
          testId="lineage-search"
        />
      }
      pagination={{ mode: 'client', size: 25 }}
      empty={{ title: t('lineage.empty.title'), description: t('lineage.empty.description') }}
      testId="lineage-datasets"
    />
  );
}

type LineageFlowNode = Node<{ node: LineageNode; start: boolean }, 'lineage'>;

/** Un nœud du graphe : un jeu (namespace, nom, qualité) ou un job. */
function LineageNodeView({ data }: NodeProps<LineageFlowNode>) {
  const { t } = useTranslation();
  const job = data.node.kind === 'job';
  const Icon = job ? PlayIcon : DatabaseIcon;
  return (
    <div
      className={cn(
        'w-64 rounded-xl border bg-surface-1 text-left transition-colors',
        data.start && 'border-signal-text',
        !data.start && 'cursor-pointer hover:border-signal-text',
      )}
      data-testid={`lineage-node-${data.node.kind ?? 'dataset'}`}
    >
      <Handle type="target" position={Position.Left} />
      <div className="flex items-center gap-2 px-3 py-2">
        <span
          className={cn(
            'inline-flex size-6 shrink-0 items-center justify-center rounded-md',
            job ? 'bg-primary-subtle text-primary-text' : 'bg-info-subtle text-info-text',
          )}
        >
          <Icon className="size-3.5" aria-hidden />
        </span>
        <span className="min-w-0 flex-1">
          <span className="block truncate font-mono text-xs text-foreground">{data.node.name}</span>
          {data.node.namespace && (
            <span className="block truncate font-mono text-2xs text-muted-foreground">
              {data.node.namespace}
            </span>
          )}
        </span>
        <Badge variant="outline" className="text-2xs font-normal text-muted-foreground">
          {t(`lineage.graph.kinds.${job ? 'job' : 'dataset'}`)}
        </Badge>
      </div>
      {!job && data.node.quality_status && (
        <div className="border-t px-3 py-1.5">
          <QualityBadge status={data.node.quality_status} />
        </div>
      )}
      <Handle type="source" position={Position.Right} />
    </div>
  );
}

const nodeTypes: Record<string, ComponentType<NodeProps<LineageFlowNode>>> = { lineage: LineageNodeView };

/**
 * Le graphe de lignage d'un jeu (`GET /lineage/graph?namespace&name&depth`) : jeux et jobs en nœuds,
 * lectures et écritures en arêtes, puis le lignage COLONNE en tableau. Un clic sur un jeu en recentre
 * le graphe ; un clic sur un job ouvre son détail. 404 `LINEAGE_DATASET_NOT_FOUND` : « introuvable ».
 */
export function LineageGraphPage({
  tenantId,
  namespace,
  name,
  depth,
  onDepthChange,
}: {
  tenantId: string;
  namespace: string;
  name: string;
  depth: number;
  onDepthChange: (depth: number) => void;
}) {
  const { t } = useTranslation();
  const graph = useQuery({
    ...lineageGraphQuery(tenantId, namespace, name, depth),
    enabled: Boolean(namespace && name),
  });
  const counts = lineageCounts(graph.data);

  const header = (
    <div className="px-6 pt-5 pb-4">
      <PageHeader
        title={t('lineage.graph.title', { name })}
        description={t('lineage.graph.subtitle', { namespace, depth })}
        meta={
          graph.data ? (
            <span className="text-2xs text-muted-foreground" data-testid="lineage-graph-count">
              {t('lineage.graph.nodeCount', counts)}
            </span>
          ) : undefined
        }
        actions={<LineageDepthSelect depth={depth} onDepthChange={onDepthChange} />}
      />
      <Link
        to={lineageHref.datasets(tenantId)}
        className="mt-2 inline-block text-xs text-muted-foreground hover:text-foreground hover:underline"
        data-testid="lineage-back"
      >
        ← {t('lineage.graph.back')}
      </Link>
    </div>
  );

  return (
    <div className="flex flex-col">
      {header}
      <LineageGraphView tenantId={tenantId} namespace={namespace} name={name} depth={depth} />
    </div>
  );
}

/** Le sélecteur de profondeur (1 à `MAX_DEPTH` sauts), partagé par la page et l'onglet du catalogue. */
export function LineageDepthSelect({
  depth,
  onDepthChange,
}: {
  depth: number;
  onDepthChange: (depth: number) => void;
}) {
  const { t } = useTranslation();
  return (
    <span className="inline-flex items-center gap-2 text-xs text-muted-foreground">
      {t('lineage.graph.depth')}
      <Select value={String(depth)} onValueChange={(value) => onDepthChange(Number(value))}>
        <SelectTrigger
          size="sm"
          className="h-7 w-16"
          aria-label={t('lineage.graph.depth')}
          data-testid="lineage-depth"
        >
          <SelectValue />
        </SelectTrigger>
        <SelectContent>
          {Array.from({ length: MAX_DEPTH }, (_, index) => index + 1).map((value) => (
            <SelectItem key={value} value={String(value)}>
              {value}
            </SelectItem>
          ))}
        </SelectContent>
      </Select>
    </span>
  );
}

/**
 * Le graphe et le lignage colonne d'un jeu, sans en-tête : la page du lignage et l'onglet Lignage
 * d'une table du catalogue (2026-10-19) le partagent. Même requête, même cache.
 */
export function LineageGraphView({
  tenantId,
  namespace,
  name,
  depth,
  notFoundTitle,
}: {
  tenantId: string;
  namespace: string;
  name: string;
  depth: number;
  notFoundTitle?: string;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const graph = useQuery({
    ...lineageGraphQuery(tenantId, namespace, name, depth),
    enabled: Boolean(namespace && name),
  });
  const startId = `dataset:${namespace}|${name}`;
  const { nodes, edges } = useMemo(() => {
    const placed = layoutLineage(graph.data ?? {});
    return {
      nodes: placed.map<LineageFlowNode>(({ node, x, y }) => ({
        id: node.id ?? '',
        type: 'lineage',
        position: { x, y },
        data: { node, start: node.id === startId },
      })),
      edges: (graph.data?.edges ?? [])
        .filter((edge) => edge.from && edge.to)
        .map<Edge>((edge) => ({
          id: `${edge.from}→${edge.to}`,
          source: edge.from!,
          target: edge.to!,
          type: 'smoothstep',
          animated: false,
        })),
    };
  }, [graph.data, startId]);

  const columns: ListColumn<ColumnLineage>[] = [
    {
      id: 'source',
      header: t('lineage.graph.columns.source'),
      sortValue: (row) => `${datasetLabel(row.from_dataset)}.${row.from_field ?? ''}`,
      cell: (row) => (
        <span className="font-mono text-xs">
          <span className="text-muted-foreground">{datasetLabel(row.from_dataset)}.</span>
          {row.from_field}
        </span>
      ),
    },
    {
      id: 'target',
      header: t('lineage.graph.columns.target'),
      sortValue: (row) => `${datasetLabel(row.to_dataset)}.${row.to_field ?? ''}`,
      cell: (row) => (
        <span className="font-mono text-xs">
          <span className="text-muted-foreground">{datasetLabel(row.to_dataset)}.</span>
          {row.to_field}
        </span>
      ),
    },
    {
      id: 'transformation',
      header: t('lineage.graph.columns.transformation'),
      cell: (row) =>
        row.transformation ? (
          <Badge variant="secondary" className="font-mono">
            {row.transformation}
          </Badge>
        ) : (
          '—'
        ),
    },
  ];

  if (graph.isPending)
    return (
      <div className="px-6">
        <ResourceState kind="loading" rows={6} />
      </div>
    );
  if (graph.error) {
    const kind = classifyError(graph.error);
    return (
      <div className="px-6">
        <ResourceState
          kind={kind}
          {...(kind === 'not-found'
            ? { title: notFoundTitle ?? t('lineage.graph.notFound') }
            : { detail: errorDetail(graph.error) })}
        />
      </div>
    );
  }

  return (
    <div className="flex flex-col">
      <div className="h-[460px] border-y" data-testid="lineage-graph">
        <ReactFlow<LineageFlowNode>
          className="graal-flow"
          nodes={nodes}
          edges={edges}
          nodeTypes={nodeTypes}
          fitView
          fitViewOptions={{ padding: 0.2 }}
          nodesDraggable={false}
          nodesConnectable={false}
          onNodeClick={(_event, node) => {
            const parsed = parseNodeId(node.id);
            if (parsed?.kind === 'dataset' && node.id !== startId)
              void navigate({
                to: '/$tenant/lineage/graph',
                params: { tenant: tenantId },
                search: { namespace: parsed.namespace, name: parsed.name, depth },
              });
            if (parsed?.kind === 'job' && node.data.node.project_id)
              void navigate({
                to: `/${tenantId}/projects/${encodeURIComponent(node.data.node.project_id)}/jobs/${encodeURIComponent(parsed.jobId)}`,
              });
          }}
          aria-label={t('lineage.graph.canvas')}
        >
          <Background variant={BackgroundVariant.Dots} gap={18} size={1} color="var(--color-border)" />
          <Controls showInteractive={false} />
        </ReactFlow>
      </div>
      <div className="pt-4">
        <ResourceListPage<ColumnLineage>
          title={t('lineage.graph.columnsTitle')}
          state={{ isPending: false, data: asPage(graph.data?.columns ?? []) }}
          columns={columns}
          rowKey={(row) => `${row.from_dataset}.${row.from_field}→${row.to_dataset}.${row.to_field}`}
          pagination={{ mode: 'client', size: 25 }}
          empty={{
            title: t('lineage.graph.noColumns.title'),
            description: t('lineage.graph.noColumns.description'),
          }}
          testId="lineage-columns"
        />
      </div>
    </div>
  );
}
