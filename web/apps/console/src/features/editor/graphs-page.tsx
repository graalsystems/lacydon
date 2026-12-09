// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import { LayoutTemplateIcon, PlusIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import type { ContractGraph } from '@/api/contract';
import { graphsQuery } from '@/api/queries';
import { Can, ResourceListPage, type ListColumn } from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { formatRelative } from '@/lib/format';
import { EntityRef } from '@/features/references/entity-ref';

/**
 * Choix du graphe à ouvrir dans l'éditeur bas-code — `GET /graphs` (`findGraphs`, message
 * `my_graph_list`/`all_graph_list` du legacy). Le legacy présentait cette liste **dans** l'iframe ;
 * ici c'est une route de la console, donc un `ResourceListPage` comme toutes les autres listes.
 *
 * `GET /graphs` accepte `page` et `size` (contrat vérifié) : pagination serveur. Ni `q` ni `sort`,
 * donc recherche et tri restent en mémoire.
 */
const PAGE_SIZE = 10;

export function GraphsPage({
  tenantId,
  page,
  onPageChange,
}: {
  tenantId: string;
  page: number;
  onPageChange: (page: number) => void;
}) {
  const { t, i18n } = useTranslation();
  const graphs = useQuery(graphsQuery(tenantId));
  const now = new Date();
  const templatesHref: string = `/${tenantId}/editor/templates`;

  const columns: ListColumn<ContractGraph>[] = [
    {
      id: 'name',
      header: t('editor.columns.name'),
      sortValue: (graph) => graph.name ?? '',
      cell: (graph) => graph.name,
    },
    {
      id: 'owner',
      header: t('editor.columns.owner'),
      sortValue: (graph) => graph.owner ?? '',
      cell: (graph) => <EntityRef tenantId={tenantId} kind="principal" id={graph.owner} />,
    },
    {
      id: 'type',
      header: t('editor.columns.type'),
      sortValue: (graph) => graph.type ?? '',
      cell: (graph) => <span className="font-mono text-xs text-muted-foreground">{graph.type ?? '—'}</span>,
    },
    {
      id: 'updated',
      header: t('workflows.columns.updated'),
      align: 'end',
      className: 'whitespace-nowrap',
      headClassName: 'whitespace-nowrap',
      sortValue: (graph) => (graph as { updated?: string }).updated ?? '',
      cell: (graph) => {
        const updated = (graph as { updated?: string }).updated;
        return (
          <span className="text-muted-foreground">
            {updated ? formatRelative(new Date(updated), now, i18n.language) : '—'}
          </span>
        );
      },
    },
  ];

  return (
    <ResourceListPage<ContractGraph>
      title={t('editor.title')}
      description={t('editor.subtitle')}
      state={{ isPending: graphs.isPending, error: graphs.error, data: graphs.data }}
      columns={columns}
      rowKey={(graph) => graph.id ?? ''}
      rowHref={(graph) => (graph.id ? `/${tenantId}/editor/${graph.id}` : undefined)}
      search={{ placeholder: t('editor.searchPlaceholder'), text: (graph) => graph.name ?? '' }}
      defaultSort={{ columnId: 'name', direction: 'asc' }}
      pagination={{ mode: 'server', page, size: PAGE_SIZE, onPageChange }}
      primaryAction={{ label: t('editor.new'), icon: PlusIcon, to: `/${tenantId}/editor/new` }}
      // « Partir d'un gabarit » (#54) : la galerie livrée avec graal-api. Lire la galerie demande
      // `/lowcode/read` sur le locataire ; sans lui, l'entrée n'existe pas.
      secondaryActions={
        <Can permission="/lowcode/read" resource={{ type: 'tenant', id: tenantId }}>
          <Button variant="outline" size="sm" asChild>
            <Link to={templatesHref} data-testid="graphs-from-template">
              <LayoutTemplateIcon />
              {t('gallery.entry')}
            </Link>
          </Button>
        </Can>
      }
      empty={{ title: t('editor.empty.title'), description: t('editor.empty.description') }}
      testId="graphs-list"
    />
  );
}
