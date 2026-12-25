// SPDX-License-Identifier: Apache-2.0
import { Link } from '@tanstack/react-router';
import type { NormalizedPage } from '@graal/api';
import {
  ChevronLeftIcon,
  ChevronRightIcon,
  ChevronsUpDownIcon,
  ChevronUpIcon,
  SearchIcon,
  type LucideIcon,
} from 'lucide-react';
import { useMemo, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select';
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/ui/table';
import { formatNumber } from '@/lib/format';
import { cn } from '@/lib/utils';
import { Can } from './can';
import { classifyError, errorDetail } from './errors';
import { PageHeader } from './page-header';
import { usePermission, type ResourceRef, type PermissionRule } from './permissions';
import { ResourceState } from './resource-state';

/**
 * `ResourceListPage` pattern — every console list goes through here.
 * It absorbs: pagination (server `page`/`size` of the contract, or memory), sorting, filters, search,
 * loading, empty, no results, no permission, 501 `feature_disabled`, error, primary action.
 *
 * What a screen never writes again: a bare `<Table>`, a skeleton, a "no items" message,
 * a pagination footer. It provides columns and a query result.
 *
 * **Sorting is always in memory**: none of the 19 paginated operations of the contract accepts a
 * `sort` parameter (checked on `merged.yaml`). On a server page, sorting therefore only reorders
 * the current page — this is documented in `CLAUDE.md` and it is not a defect of the pattern.
 */
export type ListColumn<T> = {
  id: string;
  /** Already translated by the screen (`t('…')`). */
  header: string;
  cell: (row: T) => ReactNode;
  /** Present = sortable column (in memory). */
  sortValue?: (row: T) => string | number | null | undefined;
  align?: 'start' | 'end';
  className?: string;
  headClassName?: string;
};

export type ListFilter<T> = {
  id: string;
  label: string;
  options: { value: string; label: string }[];
  match: (row: T, value: string) => boolean;
};

export type ListPagination =
  | { mode: 'server'; page: number; size: number; onPageChange: (page: number) => void }
  | { mode: 'client'; size?: number };

export type ListQueryState<T> = {
  isPending: boolean;
  error?: unknown;
  data?: NormalizedPage<T> | undefined;
};

export type ListPrimaryAction = {
  label: string;
  icon?: LucideIcon;
  to?: string;
  onClick?: () => void;
  /** Goes through `Can` in `disable` mode: visible, never clickable without the permission. */
  permission?: string;
  resource?: ResourceRef;
  or?: PermissionRule['or'];
  and?: PermissionRule['and'];
};

type SortState = { columnId: string; direction: 'asc' | 'desc' } | null;

/** Wraps a "bare array" response of the contract in the paginated shape expected here. */
export function asPage<T>(items: T[] | undefined): NormalizedPage<T> | undefined {
  if (!items) return undefined;
  return { items, total: items.length, page: 0, size: items.length, pages: 1 };
}

export function ResourceListPage<T>({
  title,
  description,
  meta,
  state,
  columns,
  rowKey,
  rowHref,
  rowActions,
  rowClassName,
  search,
  filters = [],
  defaultSort = null,
  pagination = { mode: 'client' },
  primaryAction,
  secondaryActions,
  serverFilters,
  empty,
  permission,
  testId = 'resource-list',
}: {
  title: string;
  description?: ReactNode;
  meta?: ReactNode;
  state: ListQueryState<T>;
  columns: ListColumn<T>[];
  rowKey: (row: T) => string;
  rowHref?: (row: T) => string | undefined;
  rowActions?: (row: T) => ReactNode;
  /** Extra classes of a row, e.g. to grey one that no longer applies (say why in a cell too). */
  rowClassName?: (row: T) => string;
  search?: { placeholder?: string; text: (row: T) => string };
  filters?: ListFilter<T>[];
  defaultSort?: SortState;
  pagination?: ListPagination;
  primaryAction?: ListPrimaryAction;
  secondaryActions?: ReactNode;
  /**
   * SERVER filters (optional): controls provided by the screen, which change the REQUEST
   * (period, principal type…) — unlike `filters`, which filter the loaded page in memory.
   * Rendered at the head of the toolbar, before the search, and ALWAYS visible (even
   * on an empty result or an error: the user must be able to remove them). The screen keeps
   * their state (and their `data-testid`); the pattern only places them.
   */
  serverFilters?: ReactNode;
  empty?: { title?: string; description?: string; action?: ReactNode };
  /** Permission required to SEE the list. Refused → "no permission" state, no query displayed. */
  permission?: { permission: string; resource: ResourceRef };
  testId?: string;
}) {
  const { t, i18n } = useTranslation();
  const locale = i18n.language;
  const [query, setQuery] = useState('');
  const [selected, setSelected] = useState<Record<string, string>>({});
  const [sort, setSort] = useState<SortState>(defaultSort);
  const [clientPage, setClientPage] = useState(0);

  const access = usePermission(permission?.permission, permission?.resource);

  const rows = useMemo(() => state.data?.items ?? [], [state.data]);
  const visible = useMemo(() => {
    const needle = query.trim().toLowerCase();
    let result = rows.filter((row) => {
      if (needle && search && !search.text(row).toLowerCase().includes(needle)) return false;
      return filters.every((filter) => {
        const value = selected[filter.id];
        return !value || value === ALL || filter.match(row, value);
      });
    });
    if (sort) {
      const column = columns.find((item) => item.id === sort.columnId);
      if (column?.sortValue) {
        const factor = sort.direction === 'asc' ? 1 : -1;
        result = [...result].sort((a, b) => factor * compare(column.sortValue?.(a), column.sortValue?.(b)));
      }
    }
    return result;
  }, [rows, query, search, filters, selected, sort, columns]);

  const size = pagination.mode === 'server' ? pagination.size : (pagination.size ?? 25);
  const pageIndex = pagination.mode === 'server' ? pagination.page : clientPage;
  const pageRows =
    pagination.mode === 'server' ? visible : visible.slice(pageIndex * size, (pageIndex + 1) * size);
  const total = pagination.mode === 'server' ? (state.data?.total ?? visible.length) : visible.length;
  const pages =
    pagination.mode === 'server' ? (state.data?.pages ?? 1) : Math.max(1, Math.ceil(total / size));
  const goTo = (next: number) =>
    pagination.mode === 'server' ? pagination.onPageChange(next) : setClientPage(next);

  // IN-MEMORY search and filters: only when there is something to filter.
  const showLocalTools = Boolean(state.data) && total + visible.length > 0;

  const header = (
    <div className="space-y-4 px-6 pt-5 pb-3">
      <PageHeader
        title={title}
        {...(description === undefined ? {} : { description })}
        {...(meta === undefined ? {} : { meta })}
        actions={
          <>
            {secondaryActions}
            {primaryAction && <PrimaryAction action={primaryAction} />}
          </>
        }
      />
      {(serverFilters || ((search || filters.length > 0) && showLocalTools)) && (
        <div className="flex flex-wrap items-center gap-2">
          {serverFilters && (
            <div className="flex flex-wrap items-center gap-2" data-testid={`${testId}-server-filters`}>
              {serverFilters}
            </div>
          )}
          {search && showLocalTools && (
            <div className="relative">
              <SearchIcon
                className="pointer-events-none absolute top-1/2 left-2.5 size-3.5 -translate-y-1/2 text-muted-foreground"
                aria-hidden
              />
              <Input
                value={query}
                onChange={(event) => {
                  setQuery(event.target.value);
                  if (pagination.mode === 'client') setClientPage(0);
                }}
                placeholder={search.placeholder ?? t('patterns.list.searchPlaceholder')}
                aria-label={search.placeholder ?? t('patterns.list.searchPlaceholder')}
                className="h-7 w-64 pl-8 text-xs"
                data-testid={`${testId}-search`}
              />
            </div>
          )}
          {(showLocalTools ? filters : []).map((filter) => (
            <Select
              key={filter.id}
              value={selected[filter.id] ?? ALL}
              onValueChange={(value) => {
                setSelected((current) => ({ ...current, [filter.id]: value }));
                if (pagination.mode === 'client') setClientPage(0);
              }}
            >
              <SelectTrigger size="sm" className="h-7 w-auto min-w-36" aria-label={filter.label}>
                <SelectValue placeholder={filter.label} />
              </SelectTrigger>
              <SelectContent>
                <SelectItem value={ALL}>{t('patterns.list.allOf', { name: filter.label })}</SelectItem>
                {filter.options.map((option) => (
                  <SelectItem key={option.value} value={option.value}>
                    {option.label}
                  </SelectItem>
                ))}
              </SelectContent>
            </Select>
          ))}
        </div>
      )}
    </div>
  );

  if (permission && !access.allowed) {
    return (
      <div className="flex h-full min-h-0 flex-col" data-testid={testId}>
        {header}
        <ResourceState kind={access.pending ? 'loading' : 'forbidden'} />
      </div>
    );
  }

  if (state.isPending) {
    return (
      <div className="flex h-full min-h-0 flex-col" data-testid={testId}>
        {header}
        <ResourceState kind="loading" />
      </div>
    );
  }

  if (state.error) {
    return (
      <div className="flex h-full min-h-0 flex-col" data-testid={testId}>
        {header}
        <ResourceState
          kind={classifyError(state.error)}
          detail={errorDetail(state.error)}
          error={state.error}
        />
      </div>
    );
  }

  const hasAnything = (state.data?.total ?? rows.length) > 0;

  return (
    <div className="flex h-full min-h-0 flex-col" data-testid={testId}>
      {header}
      {!hasAnything ? (
        <ResourceState
          kind="empty"
          {...(empty?.title ? { title: empty.title } : {})}
          {...(empty?.description ? { description: empty.description } : {})}
          {...(empty?.action
            ? { action: empty.action }
            : primaryAction
              ? { action: <PrimaryAction action={primaryAction} /> }
              : {})}
        />
      ) : pageRows.length === 0 ? (
        <ResourceState
          kind="no-results"
          action={
            <Button
              variant="outline"
              size="sm"
              data-testid={`${testId}-clear-filters`}
              onClick={() => {
                setQuery('');
                setSelected({});
                goTo(0);
              }}
            >
              {t('patterns.list.clearFilters')}
            </Button>
          }
        />
      ) : (
        <div className="min-h-0 flex-1 overflow-auto border-t">
          <Table>
            <TableHeader className="sticky top-0 z-10 bg-surface-1">
              <TableRow className="hover:bg-transparent">
                {columns.map((column) => (
                  <TableHead
                    key={column.id}
                    className={cn(column.align === 'end' && 'text-right', column.headClassName)}
                    {...(column.sortValue ? { 'aria-sort': ariaSort(sort, column.id) } : {})}
                  >
                    {column.sortValue ? (
                      <button
                        type="button"
                        className="inline-flex items-center gap-1 uppercase hover:text-foreground"
                        data-testid={`${testId}-sort-${column.id}`}
                        onClick={() => setSort(nextSort(sort, column.id))}
                      >
                        {column.header}
                        {sort?.columnId === column.id ? (
                          <ChevronUpIcon
                            className={cn('size-3', sort.direction === 'desc' && 'rotate-180')}
                            aria-hidden
                          />
                        ) : (
                          <ChevronsUpDownIcon className="size-3 opacity-50" aria-hidden />
                        )}
                        <span className="sr-only">
                          {t(`patterns.list.sort.${sort?.columnId === column.id ? sort.direction : 'none'}`)}
                        </span>
                      </button>
                    ) : (
                      column.header
                    )}
                  </TableHead>
                ))}
                {rowActions && <TableHead className="w-10 pr-6" />}
              </TableRow>
            </TableHeader>
            <TableBody>
              {pageRows.map((row) => {
                const href = rowHref?.(row);
                return (
                  <TableRow
                    key={rowKey(row)}
                    className={cn('group', rowClassName?.(row))}
                    data-row-id={rowKey(row)}
                  >
                    {columns.map((column, index) => (
                      <TableCell
                        key={column.id}
                        className={cn(column.align === 'end' && 'text-right', column.className)}
                      >
                        {index === 0 && href ? (
                          <Link
                            to={href}
                            className="font-medium text-foreground hover:text-primary-text hover:underline"
                          >
                            {column.cell(row)}
                          </Link>
                        ) : (
                          column.cell(row)
                        )}
                      </TableCell>
                    ))}
                    {rowActions && <TableCell className="pr-6 text-right">{rowActions(row)}</TableCell>}
                  </TableRow>
                );
              })}
            </TableBody>
          </Table>
        </div>
      )}

      {hasAnything && pageRows.length > 0 && (
        <div className="flex h-11 shrink-0 items-center justify-between border-t px-6 text-xs text-muted-foreground">
          <span className="tabular-nums" data-testid={`${testId}-range`}>
            {t('patterns.list.range', {
              from: formatNumber(pageIndex * size + 1, locale),
              to: formatNumber(pageIndex * size + pageRows.length, locale),
              total: formatNumber(total, locale),
            })}
          </span>
          <div className="flex items-center gap-1">
            <Button
              variant="outline"
              size="icon-xs"
              disabled={pageIndex <= 0}
              aria-label={t('patterns.list.previousPage')}
              data-testid={`${testId}-previous`}
              onClick={() => goTo(pageIndex - 1)}
            >
              <ChevronLeftIcon />
            </Button>
            <Button
              variant="outline"
              size="icon-xs"
              disabled={pageIndex >= pages - 1}
              aria-label={t('patterns.list.nextPage')}
              data-testid={`${testId}-next`}
              onClick={() => goTo(pageIndex + 1)}
            >
              <ChevronRightIcon />
            </Button>
          </div>
        </div>
      )}
    </div>
  );
}

const ALL = '__all__';

function ariaSort(sort: SortState, columnId: string): 'ascending' | 'descending' | 'none' {
  if (sort?.columnId !== columnId) return 'none';
  return sort.direction === 'asc' ? 'ascending' : 'descending';
}

function nextSort(current: SortState, columnId: string): SortState {
  if (current?.columnId !== columnId) return { columnId, direction: 'asc' };
  if (current.direction === 'asc') return { columnId, direction: 'desc' };
  return null;
}

function compare(a: unknown, b: unknown): number {
  if (a === b) return 0;
  if (a === null || a === undefined) return 1;
  if (b === null || b === undefined) return -1;
  if (typeof a === 'number' && typeof b === 'number') return a - b;
  return String(a).localeCompare(String(b));
}

function PrimaryAction({ action }: { action: ListPrimaryAction }) {
  const Icon = action.icon;
  const button = (
    <Button
      {...(action.to ? { asChild: true } : { onClick: action.onClick })}
      data-testid="resource-list-primary-action"
    >
      {action.to ? (
        <Link to={action.to}>
          {Icon && <Icon />}
          {action.label}
        </Link>
      ) : (
        <>
          {Icon && <Icon />}
          {action.label}
        </>
      )}
    </Button>
  );
  if (!action.permission || !action.resource) return button;
  return (
    <Can
      permission={action.permission}
      resource={action.resource}
      or={action.or}
      and={action.and}
      mode="disable"
    >
      {button}
    </Can>
  );
}
