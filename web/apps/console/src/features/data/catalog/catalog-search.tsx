// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import { TableIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { asPage, ResourceListPage, type ListColumn } from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Label } from '@/components/ui/label';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select';
import { Switch } from '@/components/ui/switch';
import { QualityBadge } from '../lineage/quality-badge';
import { ServerSearch } from '../server-search';
import {
  CATALOG_FACETS,
  catalogFacetsQuery,
  catalogSearchQuery,
  searchResultHref,
  type CatalogFacet,
  type CatalogSearchParams,
  type FacetCount,
  type TableSearchResult,
} from './catalog-api';
import { CertificationBadge, PrincipalLabel, TagChips } from './catalog-governance-view';
import { usePrincipalOptions } from './use-principal-options';

/**
 * Barre de recherche du catalogue (lot L07, F5.3 ; facettes et colonnes le 2026-10-19) : `GET /tables`
 * sur le nom, la description, les tags, les termes de glossaire et les colonnes des tables, filtrée
 * par `/catalog/read` sur chaque catalogue AVANT la limite. Deux champs : le texte libre, et une
 * recherche par nom de colonne (`column`).
 */
export function CatalogSearchBar({
  params,
  onChange,
}: {
  params: CatalogSearchParams;
  onChange: (params: CatalogSearchParams) => void;
}) {
  const { t } = useTranslation();
  const set = (key: 'search' | 'column', value: string) => {
    const next = { ...params };
    if (value) next[key] = value;
    else delete next[key];
    onChange(next);
  };
  return (
    <div className="flex flex-wrap items-center gap-4 px-6 pt-5">
      <ServerSearch
        key={`search:${params.search ?? ''}`}
        value={params.search ?? ''}
        onSearch={(value) => set('search', value)}
        placeholder={t('catalogSearch.placeholder')}
        submitLabel={t('catalogSearch.submit')}
        clearLabel={t('catalogSearch.clear')}
        testId="catalog-search"
      />
      <ServerSearch
        key={`column:${params.column ?? ''}`}
        value={params.column ?? ''}
        onSearch={(value) => set('column', value)}
        placeholder={t('catalogSearch.columnPlaceholder')}
        submitLabel={t('catalogSearch.columnSubmit')}
        clearLabel={t('catalogSearch.clear')}
        testId="catalog-column-search"
      />
    </div>
  );
}

const ALL = '__all__';

/** Une facette : ses valeurs et leurs comptes (sans la limite de la recherche), « toutes » en tête. */
function FacetSelect({
  facet,
  counts,
  value,
  onChange,
}: {
  facet: CatalogFacet;
  counts: FacetCount[];
  value: string | undefined;
  onChange: (value: string | undefined) => void;
}) {
  const { t } = useTranslation();
  /** Libellé d'une valeur : énumérations du contrat traduites, le reste (tags, catalogues) tel quel. */
  const label = (raw: string): string => {
    const certification = facet === 'certification' ? oneOf(CERTIFICATION_VALUES, raw) : undefined;
    if (certification) return t(`catalogTable.certification.${certification}`);
    const classification = facet === 'classification' ? oneOf(CLASSIFICATION_VALUES, raw) : undefined;
    if (classification) return t(`catalogTable.classification.${classification}`);
    const quality = facet === 'quality' ? oneOf(QUALITY_VALUES, raw) : undefined;
    if (quality) return t(`quality.statuses.${quality}`);
    return raw;
  };
  const options = counts.filter((count) => count.value);
  // La valeur posée reste proposée même si son compte est tombé à zéro : on doit pouvoir la retirer.
  if (value && !options.some((count) => count.value === value)) options.unshift({ value, count: 0 });
  return (
    <Select value={value ?? ALL} onValueChange={(next) => onChange(next === ALL ? undefined : next)}>
      <SelectTrigger
        size="sm"
        className="h-7 min-w-36 text-xs"
        aria-label={t(`catalogSearch.facets.${facet}`)}
        data-testid={`catalog-facet-${facet}`}
      >
        <SelectValue />
      </SelectTrigger>
      <SelectContent>
        <SelectItem value={ALL}>
          {t('catalogSearch.facets.all', { facet: t(`catalogSearch.facets.${facet}`) })}
        </SelectItem>
        {options.map((count) => (
          <SelectItem key={count.value} value={count.value as string}>
            {t('catalogSearch.facets.option', {
              value: label(count.value as string),
              count: count.count ?? 0,
            })}
          </SelectItem>
        ))}
      </SelectContent>
    </Select>
  );
}

const CERTIFICATION_VALUES = ['certified', 'deprecated', 'none'] as const;
const CLASSIFICATION_VALUES = ['public', 'internal', 'confidential', 'sensitive', 'pii'] as const;
const QUALITY_VALUES = ['passed', 'warning', 'failed', 'unknown'] as const;
const oneOf = <T extends string>(values: readonly T[], raw: string): T | undefined =>
  values.find((value) => value === raw);

/** Les tables trouvées, chacune ouvrant sa page du catalogue ; facettes en filtres SERVEUR. */
export function CatalogSearchResults({
  tenantId,
  params,
  onChange,
}: {
  tenantId: string;
  params: CatalogSearchParams;
  onChange: (params: CatalogSearchParams) => void;
}) {
  const { t } = useTranslation();
  const results = useQuery(catalogSearchQuery(tenantId, params));
  const facets = useQuery(catalogFacetsQuery(tenantId, params));
  const principals = usePrincipalOptions(tenantId);
  const setFacet = (facet: CatalogFacet, value: string | undefined) => {
    const next = { ...params };
    if (value) next[facet] = value;
    else delete next[facet];
    onChange(next);
  };
  const columns: ListColumn<TableSearchResult>[] = [
    {
      id: 'table',
      header: t('catalogSearch.columns.table'),
      sortValue: (row) => row.table ?? '',
      cell: (row) => {
        const href = searchResultHref(tenantId, row);
        const label = (
          <span className="inline-flex items-center gap-1.5">
            <TableIcon className="size-3.5 text-muted-foreground" aria-hidden />
            <span
              className={row.status === 'dropped' ? 'font-mono text-xs line-through' : 'font-mono text-xs'}
            >
              {row.table}
            </span>
          </span>
        );
        return (
          <span className="inline-flex flex-col gap-0.5">
            <span className="inline-flex items-center gap-2">
              {href ? (
                <Link
                  to={href}
                  className="font-medium text-foreground hover:text-signal-text hover:underline"
                >
                  {label}
                </Link>
              ) : (
                label
              )}
              {row.status === 'dropped' && (
                <Badge variant="warning">{t('catalogTable.status.dropped')}</Badge>
              )}
            </span>
            {row.qualified_name && (
              <span className="font-mono text-2xs text-muted-foreground">{row.qualified_name}</span>
            )}
          </span>
        );
      },
    },
    {
      id: 'location',
      header: t('catalogSearch.columns.location'),
      sortValue: (row) => `${row.layer ?? ''}/${row.database ?? ''}`,
      cell: (row) => (
        <span className="font-mono text-2xs text-muted-foreground">
          {row.layer} / {row.database}
        </span>
      ),
    },
    {
      id: 'owner',
      header: t('catalogSearch.columns.owner'),
      cell: (row) =>
        row.owner ? (
          <PrincipalLabel principal={row.owner} options={principals} />
        ) : (
          <span className="text-muted-foreground">—</span>
        ),
    },
    {
      id: 'certification',
      header: t('catalogSearch.columns.certification'),
      cell: (row) => <CertificationBadge status={row.certification} />,
    },
    {
      id: 'tags',
      header: t('catalogSearch.columns.tags'),
      cell: (row) => <TagChips tags={row.tags} />,
    },
    {
      id: 'fields',
      header: t('catalogSearch.columns.fields'),
      cell: (row) =>
        row.matched_fields?.length ? (
          <span className="inline-flex flex-wrap gap-1">
            {row.matched_fields.map((field) => (
              <span
                key={field}
                className="rounded-md bg-surface-2 px-1.5 py-0.5 font-mono text-2xs text-muted-foreground"
              >
                {field}
              </span>
            ))}
          </span>
        ) : (
          <span className="block max-w-[22rem] truncate text-muted-foreground">{row.description ?? '—'}</span>
        ),
    },
    {
      id: 'quality',
      header: t('catalogSearch.columns.quality'),
      cell: (row) => <QualityBadge status={row.quality_status} />,
    },
  ];
  const count = results.data?.length ?? 0;
  const total = facets.data?.total;
  const criteria = [params.search, params.column].filter(Boolean).join(' · ');
  return (
    <ResourceListPage<TableSearchResult>
      title={t('catalogSearch.title')}
      meta={
        results.data ? (
          <span className="text-2xs text-muted-foreground" data-testid="catalog-search-meta">
            {criteria
              ? t('catalogSearch.meta', { count, search: criteria })
              : t('catalogSearch.metaFacets', { count })}
            {total !== undefined && total > count && ` ${t('catalogSearch.metaTotal', { total })}`}
          </span>
        ) : undefined
      }
      serverFilters={
        <>
          {CATALOG_FACETS.map((facet) => (
            <FacetSelect
              key={facet}
              facet={facet}
              counts={facets.data?.facets?.[facet] ?? []}
              value={params[facet]}
              onChange={(value) => setFacet(facet, value)}
            />
          ))}
          <span className="inline-flex items-center gap-2">
            <Switch
              id="catalog-include-dropped"
              checked={params.include_dropped === true}
              onCheckedChange={(checked) => {
                const next = { ...params };
                if (checked) next.include_dropped = true;
                else delete next.include_dropped;
                onChange(next);
              }}
              data-testid="catalog-include-dropped"
            />
            <Label htmlFor="catalog-include-dropped" className="text-xs text-muted-foreground">
              {t('catalogSearch.includeDropped')}
            </Label>
          </span>
        </>
      }
      state={{ isPending: results.isPending, error: results.error, data: asPage(results.data) }}
      columns={columns}
      rowKey={(row) =>
        row.table_id ?? `${row.layer_id ?? row.layer ?? ''}|${row.database ?? ''}|${row.table ?? ''}`
      }
      pagination={{ mode: 'client', size: 25 }}
      empty={{ title: t('catalogSearch.empty.title'), description: t('catalogSearch.empty.description') }}
      testId="catalog-search-results"
    />
  );
}
