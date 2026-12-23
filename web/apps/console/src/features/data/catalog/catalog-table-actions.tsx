// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import {
  BracesIcon,
  ChevronDownIcon,
  DatabaseZapIcon,
  NotebookPenIcon,
  PlusIcon,
  ShieldCheckIcon,
} from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Can, classifyError, ResourceState } from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { CodeBlock } from '@/components/ui/code-block';
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import { Tooltip, TooltipContent, TooltipTrigger } from '@/components/ui/tooltip';
import { isStarting, sessionsQuery } from '@/features/sessions/session-api';
import { warehousesQuery } from '../warehouses/warehouse-api';
import { warehouseStatus } from '../warehouses/warehouse-model';
import type { CatalogPath, ContractCatalogTable } from './catalog-api';
import { GovernanceDialog } from './catalog-governance-view';
import {
  engineNames,
  notebookSnippet,
  selectStatement,
  SNIPPET_KINDS,
  SNIPPET_LANGUAGE,
  snippet,
  type EngineNames,
} from './catalog-snippets';

/**
 * Actions of a catalog table (2026-10-19) — the catalog → execution bridge:
 *   - "Query in the SQL editor": the editor of the tenant's Trino warehouse
 *     (`/$tenant/sql/$warehouseId/query?sql=`), prefilled with `SELECT * FROM <qualified_name> LIMIT 100`;
 *   - "Open in a notebook": an interactive Python session (ADR 0042 §5, the only notebook flow
 *     of the console where code can be placed), cell prefilled with `graal.read_table(...)`;
 *   - "Copy a snippet": Trino, Spark, Python, Dask, DuckDB, JDBC (`catalog-snippets.ts`);
 *   - "Governance": owner, stewards, tags, certification, glossary (`/catalog/edit`).
 * The first three only make sense for a table known to the engine. The pattern's header does not
 * wrap its actions: notebook and snippets share a "Use" menu, so that the table's title
 * stays readable at 1440 px.
 */
export function TableActions({
  tenantId,
  path,
  table,
}: {
  tenantId: string;
  path: CatalogPath;
  table: ContractCatalogTable;
}) {
  const { t } = useTranslation();
  const names = engineNames(table);
  const [snippets, setSnippets] = useState(false);
  const [notebook, setNotebook] = useState(false);
  const [governance, setGovernance] = useState(false);
  return (
    <>
      {names && <QueryInEditor tenantId={tenantId} names={names} />}
      {names && (
        <DropdownMenu>
          <DropdownMenuTrigger asChild>
            <Button variant="outline" data-testid="catalog-use">
              {t('catalogTable.actions.use')}
              <ChevronDownIcon className="size-3.5 text-muted-foreground" />
            </Button>
          </DropdownMenuTrigger>
          <DropdownMenuContent align="end">
            <DropdownMenuItem onSelect={() => setNotebook(true)} data-testid="catalog-open-notebook">
              <NotebookPenIcon />
              {t('catalogTable.actions.notebook')}
            </DropdownMenuItem>
            <DropdownMenuItem onSelect={() => setSnippets(true)} data-testid="catalog-snippets">
              <BracesIcon />
              {t('catalogTable.actions.snippets')}
            </DropdownMenuItem>
          </DropdownMenuContent>
        </DropdownMenu>
      )}
      {table.id && (
        <Can permission="/catalog/edit" resource={{ type: 'catalog', id: table.id }} mode="hide">
          <Button variant="outline" onClick={() => setGovernance(true)} data-testid="catalog-edit-governance">
            <ShieldCheckIcon />
            {t('catalogTable.actions.governance')}
          </Button>
        </Can>
      )}
      {names && <SnippetsDialog open={snippets} onOpenChange={setSnippets} names={names} />}
      {names && notebook && <NotebookDialog tenantId={tenantId} names={names} onOpenChange={setNotebook} />}
      {governance && (
        <GovernanceDialog
          open={governance}
          onOpenChange={setGovernance}
          tenantId={tenantId}
          path={path}
          table={table}
        />
      )}
    </>
  );
}

/**
 * The tenant's `trino` warehouse (ADR 0029: it carries the WHOLE tenant): a running one first.
 * No Trino warehouse: the button stays visible, greyed out, and says why.
 */
function QueryInEditor({ tenantId, names }: { tenantId: string; names: EngineNames }) {
  const { t } = useTranslation();
  const warehouses = useQuery(warehousesQuery(tenantId, 0));
  const trino = (warehouses.data?.items ?? []).filter(
    (warehouse) => warehouse.options?.type === 'trino' && warehouse.id,
  );
  const target = trino.find((warehouse) => warehouseStatus(warehouse.status) === 'running') ?? trino[0];
  // Short label in the header; the tooltip states the action in full.
  const label = (
    <>
      <DatabaseZapIcon />
      {t('catalogTable.actions.queryShort')}
    </>
  );
  if (!target?.id)
    return (
      <Tooltip>
        <TooltipTrigger asChild>
          {/* Same shape as `Can mode="disable"`: the disabled button, the tooltip on its wrapper. */}
          <span className="inline-flex cursor-not-allowed">
            <Button variant="outline" disabled data-testid="catalog-query-sql">
              {label}
            </Button>
          </span>
        </TooltipTrigger>
        <TooltipContent>
          {warehouses.isPending
            ? t('catalogTable.actions.queryLoading')
            : t('catalogTable.actions.queryNoWarehouse')}
        </TooltipContent>
      </Tooltip>
    );
  return (
    <Tooltip>
      <TooltipTrigger asChild>
        <Button variant="outline" asChild>
          <Link
            to="/$tenant/sql/$warehouseId/query"
            params={{ tenant: tenantId, warehouseId: target.id }}
            search={{ sql: selectStatement(names) }}
            className="no-underline"
            data-testid="catalog-query-sql"
          >
            {label}
          </Link>
        </Button>
      </TooltipTrigger>
      <TooltipContent>{t('catalogTable.actions.query')}</TooltipContent>
    </Tooltip>
  );
}

function SnippetsDialog({
  open,
  onOpenChange,
  names,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  names: EngineNames;
}) {
  const { t } = useTranslation();
  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="sm:max-w-2xl" data-testid="catalog-snippets-dialog">
        <DialogHeader>
          <DialogTitle>{t('catalogTable.snippets.title')}</DialogTitle>
          <DialogDescription>
            {t('catalogTable.snippets.description', { name: names.qualified })}
          </DialogDescription>
        </DialogHeader>
        <Tabs defaultValue="trino">
          <TabsList aria-label={t('catalogTable.snippets.title')}>
            {SNIPPET_KINDS.map((kind) => (
              <TabsTrigger key={kind} value={kind} data-testid={`catalog-snippet-tab-${kind}`}>
                {t(`catalogTable.snippets.kinds.${kind}`)}
              </TabsTrigger>
            ))}
          </TabsList>
          {SNIPPET_KINDS.map((kind) => (
            <TabsContent key={kind} value={kind} className="space-y-2 pt-3">
              <CodeBlock
                code={snippet(kind, names)}
                label={t(`catalogTable.snippets.languages.${SNIPPET_LANGUAGE[kind]}`)}
                wrap
                data-testid={`catalog-snippet-${kind}`}
              />
              <p className="text-2xs text-muted-foreground">{t(`catalogTable.snippets.hints.${kind}`)}</p>
            </TabsContent>
          ))}
        </Tabs>
      </DialogContent>
    </Dialog>
  );
}

/** Choose a Python session, or create one; the first cell carries the `graal` snippet. */
function NotebookDialog({
  tenantId,
  names,
  onOpenChange,
}: {
  tenantId: string;
  names: EngineNames;
  onOpenChange: (open: boolean) => void;
}) {
  const { t } = useTranslation();
  const sessions = useQuery(sessionsQuery(tenantId));
  const code = notebookSnippet(names);
  return (
    <Dialog open onOpenChange={onOpenChange}>
      <DialogContent data-testid="catalog-notebook-dialog">
        <DialogHeader>
          <DialogTitle>{t('catalogTable.notebook.title')}</DialogTitle>
          <DialogDescription>{t('catalogTable.notebook.description')}</DialogDescription>
        </DialogHeader>
        <CodeBlock code={code} label={t('catalogTable.snippets.languages.python')} />
        {sessions.isPending ? (
          <ResourceState kind="loading" rows={2} />
        ) : sessions.error ? (
          <ResourceState kind={classifyError(sessions.error)} />
        ) : (
          <ul className="space-y-1.5" aria-label={t('catalogTable.notebook.sessions')}>
            {(sessions.data ?? [])
              .filter((session) => session.id)
              .map((session) => (
                <li key={session.id}>
                  <Link
                    to="/$tenant/sessions/$sessionId"
                    params={{ tenant: tenantId, sessionId: session.id as string }}
                    search={{ code }}
                    className="flex items-center justify-between rounded-lg border px-3 py-2 text-control hover:bg-surface-2"
                    data-testid="catalog-notebook-session"
                  >
                    <span className="font-mono text-xs">{session.name ?? session.id}</span>
                    <span className="text-2xs text-muted-foreground">
                      {isStarting(session.status)
                        ? t('catalogTable.notebook.starting')
                        : (session.kernel ?? 'python3')}
                    </span>
                  </Link>
                </li>
              ))}
          </ul>
        )}
        <Can permission="/workspace/create" resource={{ type: 'tenant', id: tenantId }} mode="disable">
          <Button variant="outline" asChild>
            <Link
              to="/$tenant/sessions/new"
              params={{ tenant: tenantId }}
              search={{ code }}
              className="no-underline"
              data-testid="catalog-notebook-new"
            >
              <PlusIcon />
              {t('catalogTable.notebook.newSession')}
            </Link>
          </Button>
        </Can>
      </DialogContent>
    </Dialog>
  );
}
