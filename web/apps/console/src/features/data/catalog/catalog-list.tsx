// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { PlusIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { asPage, ResourceListPage, type ListColumn } from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { formatRelative } from '@/lib/format';
import {
  catalogChildrenQuery,
  childLevel,
  childPath,
  consoleHref,
  parentHref,
  segmentOf,
  type CatalogParent,
  type ContractCatalogEntry,
  type ContractCatalogField,
  type ContractCatalogTable,
} from './catalog-api';
import { useCatalogCreateGuard } from './catalog-guards';

type Row = ContractCatalogTable & ContractCatalogField;

/**
 * Une collection du catalogue — les couches à la racine, les bases d'une couche, les tables
 * d'une base, les champs d'une table. Un seul écran paramétré par le niveau : les colonnes
 * changent (format et emplacement d'une table, type d'un champ), le reste est le pattern.
 *
 * Chaque niveau rend un tableau nu au contrat : pagination en mémoire.
 */
export function CatalogChildrenList({
  tenantId,
  parent,
  title,
  description,
}: {
  tenantId: string;
  parent: CatalogParent;
  title: string;
  description?: string;
}) {
  const { t, i18n } = useTranslation();
  const level = childLevel(parent);
  const children = useQuery(catalogChildrenQuery(tenantId, parent));
  // ADR 0096 : `/catalog/create` sur le locataire pour une couche, `/catalog/edit` sur la couche au-dessous.
  const createGuard = useCatalogCreateGuard(tenantId, parent);
  const now = new Date();

  const name: ListColumn<Row> = {
    id: 'name',
    header: t('data.catalog.columns.name'),
    sortValue: (entry) => entry.name ?? entry.technical_name ?? '',
    cell: (entry) => (
      <span className="inline-flex flex-col">
        <span>{entry.name ?? entry.technical_name}</span>
        {entry.technical_name && entry.technical_name !== entry.name && (
          <span className="font-mono text-2xs text-muted-foreground">{entry.technical_name}</span>
        )}
      </span>
    ),
  };
  const technical: ListColumn<Row> = {
    id: 'technicalName',
    header: t('data.catalog.columns.technicalName'),
    sortValue: (entry) => entry.technical_name ?? '',
    cell: (entry) => (
      <span className="font-mono text-xs text-muted-foreground">{entry.technical_name ?? '—'}</span>
    ),
  };
  const descriptionColumn: ListColumn<Row> = {
    id: 'description',
    header: t('data.catalog.columns.description'),
    cell: (entry) => (
      <span className="block max-w-[28rem] truncate text-muted-foreground">{entry.description ?? '—'}</span>
    ),
  };
  const updated: ListColumn<Row> = {
    id: 'updated',
    header: t('data.catalog.columns.updated'),
    align: 'end',
    className: 'whitespace-nowrap',
    headClassName: 'whitespace-nowrap',
    sortValue: (entry) => entry.updated ?? '',
    cell: (entry) => (
      <span className="text-muted-foreground">
        {entry.updated ? formatRelative(new Date(entry.updated), now, i18n.language) : '—'}
      </span>
    ),
  };

  const columns: ListColumn<Row>[] =
    level === 'field'
      ? [
          {
            ...name,
            cell: (entry) => <span className="font-mono text-xs">{entry.technical_name ?? entry.name}</span>,
          },
          {
            id: 'type',
            header: t('data.catalog.columns.type'),
            sortValue: (entry) => entry.type ?? '',
            cell: (entry) => (
              <Badge variant="secondary" className="font-mono">
                {entry.type ?? '—'}
              </Badge>
            ),
          },
          {
            id: 'nullable',
            header: t('data.catalog.columns.nullable'),
            sortValue: (entry) => (entry.nullable === false ? 0 : 1),
            cell: (entry) => (
              <span className="text-muted-foreground">
                {entry.nullable === false ? t('data.common.no') : t('data.common.yes')}
              </span>
            ),
          },
          descriptionColumn,
        ]
      : level === 'table'
        ? [
            name,
            {
              id: 'format',
              header: t('data.catalog.columns.format'),
              sortValue: (entry) => entry.format ?? '',
              cell: (entry) => (entry.format ? <Badge variant="secondary">{entry.format}</Badge> : '—'),
            },
            {
              id: 'location',
              header: t('data.catalog.columns.location'),
              cell: (entry) => (
                <span className="block max-w-80 truncate font-mono text-2xs text-muted-foreground">
                  {entry.uri ?? '—'}
                </span>
              ),
            },
            descriptionColumn,
            updated,
          ]
        : [name, technical, descriptionColumn, updated];

  const href = (entry: ContractCatalogEntry) => {
    const segment = segmentOf(entry);
    return segment ? consoleHref(tenantId, childPath(parent, segment)) : undefined;
  };

  return (
    <ResourceListPage<Row>
      title={title}
      {...(description === undefined ? {} : { description })}
      state={{
        isPending: children.isPending,
        error: children.error,
        data: asPage(children.data as Row[] | undefined),
      }}
      columns={columns}
      rowKey={(entry) => entry.id ?? entry.technical_name ?? ''}
      rowHref={href}
      search={{
        placeholder: t(`data.catalog.search.${level}`),
        text: (entry) => `${entry.name ?? ''} ${entry.technical_name ?? ''} ${entry.description ?? ''}`,
      }}
      defaultSort={level === 'field' ? null : { columnId: 'name', direction: 'asc' }}
      pagination={{ mode: 'client', size: 25 }}
      primaryAction={{
        label: t(`data.catalog.new.${level}`),
        icon: PlusIcon,
        to: `${parentHref(tenantId, parent)}/new`,
        ...createGuard,
      }}
      empty={{
        title: t(`data.catalog.empty.${level}.title`),
        description: t(`data.catalog.empty.${level}.description`),
      }}
      testId={`catalog-${level}-list`}
    />
  );
}
