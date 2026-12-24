// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { SearchIcon } from 'lucide-react';
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { ResourceListPage, type ListColumn } from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Input } from '@/components/ui/input';
import { formatRelative } from '@/lib/format';
import { SEARCH_TYPES, hrefOf, searchQuery, toRows, type SearchRow } from './search-api';

/** Delay between the last keystroke and the request: one request per pause, not per key. */
export const SEARCH_DEBOUNCE_MS = 250;

/**
 * Global search (ADR 0043) — `GET /search`. The term lives in the URL (`?q=`): a link, a
 * reload or the ⌘K palette open the same search. The order stays the server's (most
 * relevant first); the type filter, for its part, filters the 50 returned results in memory.
 */
export function SearchPage({
  tenantId,
  query,
  onQueryChange,
}: {
  tenantId: string;
  query: string;
  onQueryChange: (next: string) => void;
}) {
  const { t, i18n } = useTranslation();
  const [draft, setDraft] = useState(query);
  const [seen, setSeen] = useState(query);

  // A navigation (palette, back button) changes `query`: the field follows — except when it is its
  // own typing coming back from the URL (a trailing space being typed does not disappear).
  if (query !== seen) {
    setSeen(query);
    if (query !== draft.trim()) setDraft(query);
  }

  useEffect(() => {
    if (draft.trim() === query.trim()) return undefined;
    const timer = setTimeout(() => onQueryChange(draft.trim()), SEARCH_DEBOUNCE_MS);
    return () => clearTimeout(timer);
  }, [draft, query, onQueryChange]);

  const q = query.trim();
  const results = useQuery(searchQuery(tenantId, q));
  const rows = toRows(results.data);
  const now = new Date();

  const columns: ListColumn<SearchRow>[] = [
    {
      id: 'name',
      header: t('search.columns.name'),
      cell: (row) => <span className="font-medium text-foreground">{row.name ?? row.id}</span>,
    },
    {
      id: 'type',
      header: t('search.columns.type'),
      className: 'w-32',
      cell: (row) => (
        <Badge variant="secondary" data-search-type={row.type}>
          {t(`search.types.${row.type}`)}
        </Badge>
      ),
    },
    {
      id: 'description',
      header: t('search.columns.description'),
      cell: (row) => <span className="line-clamp-1 text-muted-foreground">{row.description ?? '—'}</span>,
    },
    {
      id: 'updated',
      header: t('search.columns.updated'),
      className: 'whitespace-nowrap',
      cell: (row) => (row.updated ? formatRelative(new Date(row.updated), now, i18n.language) : '—'),
    },
  ];

  return (
    <ResourceListPage<SearchRow>
      title={t('search.title')}
      description={t('search.subtitle')}
      meta={<p className="max-w-2xl text-2xs text-muted-foreground">{t('search.hint')}</p>}
      state={{
        // Without a term, nothing is requested: the page is not "loading".
        isPending: q.length > 0 && results.isPending,
        error: results.error,
        data: { items: rows, total: rows.length, page: 0, size: rows.length, pages: 1 },
      }}
      columns={columns}
      rowKey={(row) => `${row.type}:${row.id}`}
      rowHref={(row) => hrefOf(tenantId, row)}
      defaultSort={null}
      filters={[
        {
          id: 'type',
          label: t('search.filter'),
          options: SEARCH_TYPES.map((type) => ({ value: type, label: t(`search.types.${type}`) })),
          match: (row, value) => row.type === value,
        },
      ]}
      serverFilters={
        <label className="relative flex w-full max-w-md items-center">
          <span className="sr-only">{t('search.label')}</span>
          <SearchIcon
            className="pointer-events-none absolute left-2.5 size-4 text-muted-foreground"
            aria-hidden
          />
          <Input
            type="search"
            value={draft}
            placeholder={t('search.placeholder')}
            onChange={(event) => setDraft(event.target.value)}
            onKeyDown={(event) => {
              if (event.key === 'Enter') onQueryChange(draft.trim());
            }}
            className="pl-8"
            // eslint-disable-next-line jsx-a11y/no-autofocus -- search screen: the field IS the screen
            autoFocus
            data-testid="search-input"
          />
        </label>
      }
      empty={
        q
          ? { title: t('search.empty.title'), description: t('search.empty.description', { query: q }) }
          : { title: t('search.prompt') }
      }
      testId="search-results"
    />
  );
}
