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

/** Délai entre la dernière frappe et la requête : une requête par pause, pas par touche. */
export const SEARCH_DEBOUNCE_MS = 250;

/**
 * Recherche globale (ADR 0043) — `GET /search`. Le terme vit dans l'URL (`?q=`) : un lien, un
 * rechargement ou la palette ⌘K ouvrent la même recherche. Le tri reste celui du serveur (le plus
 * pertinent d'abord) ; le filtre de type, lui, filtre en mémoire les 50 résultats rendus.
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

  // Une navigation (palette, retour arrière) change `query` : le champ suit — sauf quand c'est sa
  // propre frappe qui revient de l'URL (un espace final en cours de saisie ne disparaît pas).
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
        // Sans terme, rien n'est demandé : la page n'est pas « en chargement ».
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
            // eslint-disable-next-line jsx-a11y/no-autofocus -- écran de recherche : le champ EST l'écran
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
