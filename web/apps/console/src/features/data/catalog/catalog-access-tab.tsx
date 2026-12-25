// SPDX-License-Identifier: Apache-2.0
import { useQueries, useQuery } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import { ShieldPlusIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Can, classifyError, ResourceState, usePermission, type ResourceRef } from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { resourceAssignmentsQuery } from '@/features/access/access-api';
import { ResourceAccess } from '@/features/access/assignment-lists';
import { GrantForm } from '@/features/access/grant-form';
import { catalogEntryQuery, entrySegment, parentOf, type CatalogPath } from './catalog-api';

/** The levels that carry rights of their own. A column follows its table. */
export type AccessPath = Exclude<CatalogPath, { level: 'field' }>;

/** Catalog Owner, Catalog Contributor, Catalog Reader: the seeded roles that mean something here. */
export const CATALOG_ROLE_IDS = [
  '0000-0000-0000-0047',
  '0000-0000-0000-0048',
  '0000-0000-0000-0049',
] as const;

const GRANT = '/catalog/grant';
const catalogResource = (id: string): ResourceRef => ({ type: 'catalog', id });

function ancestorsOf(path: AccessPath): AccessPath[] {
  const parent = parentOf(path) as AccessPath | undefined;
  return parent ? [parent, ...ancestorsOf(parent)] : [];
}

/**
 * Where the caller holds the right to share, for the entry and then each level above (nearest
 * first). Sharing comes down the tree: the owner of a catalog shares its databases and tables, but
 * `/permissions` answers for one resource only, hence one question per level.
 */
function useShareHolders(ids: (string | undefined)[]) {
  const refs = [0, 1, 2].map((index) => {
    const id = ids[index];
    return id ? catalogResource(id) : undefined;
  });
  // Three calls whatever the depth (table, database, layer): the order of hooks must not move.
  const own = usePermission(refs[0] && GRANT, refs[0]);
  const parent = usePermission(refs[1] && GRANT, refs[1]);
  const top = usePermission(refs[2] && GRANT, refs[2]);
  const held = [own, parent, top].map((verdict, index) => (verdict.allowed ? refs[index] : undefined));
  return {
    holders: ids.map((_, index) => held.slice(index).find(Boolean)),
    // Until then, the screen must not claim that the caller only sees their own assignments.
    pending: [own, parent, top].some((verdict) => verdict.pending),
  };
}

/**
 * Who has access to a catalog, a database or a table. Rights add up (organization, catalog,
 * database, table): the entry's own assignments can be changed here, the ones given higher up are
 * only shown. `GET /assignments` returns everything to whoever may share the resource, and only
 * their own assignments to anyone else, which the screen says.
 */
export function CatalogAccessTab({
  tenantId,
  path,
  entryId,
}: {
  tenantId: string;
  path: AccessPath;
  entryId: string | undefined;
}) {
  const { t } = useTranslation();
  const [granting, setGranting] = useState(false);
  const ancestors = ancestorsOf(path);
  const entries = useQueries({
    queries: ancestors.map((ancestor) => catalogEntryQuery(tenantId, ancestor)),
  });
  const ancestorIds = entries.map((entry) => (entry.data as { id?: string } | undefined)?.id);
  const { holders, pending } = useShareHolders([entryId, ...ancestorIds]);
  const [holder, ...ancestorHolders] = holders;

  if (!entryId) return <ResourceState kind="loading" rows={3} />;
  const resource = catalogResource(entryId);
  const parent = ancestors[0];

  return (
    <div className="space-y-6" data-testid="catalog-access">
      <p className="px-6 text-control text-muted-foreground" data-testid="catalog-access-above">
        {t(`catalogAccess.above.${path.level}`)}{' '}
        {parent ? (
          <Link
            {...parentLink(tenantId, parent)}
            search={{ tab: 'access' }}
            className="text-signal-text hover:underline"
          >
            {t(`catalogAccess.aboveLink.${path.level}`, { name: entrySegment(parent) })}
          </Link>
        ) : (
          // The list of every assignment is the administrators': no link that would end in a refusal.
          <Can permission="/tenant/admin" resource={{ type: 'tenant', id: tenantId }}>
            <Link
              to="/$tenant/roles/assignments"
              params={{ tenant: tenantId }}
              className="text-signal-text hover:underline"
            >
              {t('catalogAccess.aboveLink.layer')}
            </Link>
          </Can>
        )}
      </p>
      {granting && holder && (
        <section className="mx-6 space-y-3 rounded-xl border bg-surface-1 p-4" data-testid="catalog-grant">
          <h3 className="text-sm font-medium text-foreground">{t('access.grant.title')}</h3>
          <GrantForm
            tenantId={tenantId}
            resource={resource}
            permissionOn={holder}
            roleIds={CATALOG_ROLE_IDS}
            roleHelp={t(`catalogAccess.roleHelp.${path.level}`)}
            onDone={() => setGranting(false)}
            onCancel={() => setGranting(false)}
            testId="catalog-grant-form"
          />
        </section>
      )}
      <ResourceAccess
        tenantId={tenantId}
        resource={resource}
        title={t(`catalogAccess.title.${path.level}`)}
        {...(holder || pending ? {} : { description: t('catalogAccess.ownOnly') })}
        shareOn={holder ?? null}
        secondaryActions={
          holder && !granting ? (
            <Button
              variant="outline"
              size="sm"
              onClick={() => setGranting(true)}
              data-testid="catalog-grant-open"
            >
              <ShieldPlusIcon />
              {t('access.grant.title')}
            </Button>
          ) : undefined
        }
        empty={
          holder
            ? {
                title: t(`catalogAccess.empty.${path.level}`),
                description: t('catalogAccess.empty.description'),
              }
            : { title: t('catalogAccess.emptyOwn') }
        }
        testId="catalog-access-own"
      />
      {ancestors.map((ancestor, index) => {
        const id = ancestorIds[index];
        return id ? (
          <InheritedRights
            key={id}
            tenantId={tenantId}
            path={ancestor}
            id={id}
            canSeeAll={Boolean(ancestorHolders[index])}
          />
        ) : null;
      })}
    </div>
  );
}

/** Route of a database or a catalog, typed so that the link can carry `?tab=`. */
function parentLink(tenantId: string, parent: AccessPath) {
  return parent.level === 'layer'
    ? { to: '/$tenant/catalog/$layer' as const, params: { tenant: tenantId, layer: parent.layer } }
    : {
        to: '/$tenant/catalog/$layer/$database' as const,
        params: {
          tenant: tenantId,
          layer: parent.layer,
          database: (parent as { database: string }).database,
        },
      };
}

/**
 * The assignments of a level above, read-only. Nothing at all when the server refuses the list, or
 * when a caller who only sees their own assignments has none there.
 */
function InheritedRights({
  tenantId,
  path,
  id,
  canSeeAll,
}: {
  tenantId: string;
  path: AccessPath;
  id: string;
  canSeeAll: boolean;
}) {
  const { t } = useTranslation();
  const resource = catalogResource(id);
  // Same key as the list below it: one request, read here to decide whether the section exists.
  const rows = useQuery(resourceAssignmentsQuery(tenantId, resource));
  if (rows.isPending) return null;
  if (rows.error && classifyError(rows.error) === 'forbidden') return null;
  if (!canSeeAll && rows.data?.length === 0) return null;
  const level = path.level === 'layer' ? 'layer' : 'database';
  return (
    <ResourceAccess
      tenantId={tenantId}
      resource={resource}
      title={t(`catalogAccess.inherited.${level}`, { name: entrySegment(path) })}
      {...(canSeeAll ? {} : { description: t('catalogAccess.ownOnly') })}
      shareOn={null}
      empty={{ title: t(`catalogAccess.inheritedEmpty.${level}`) }}
      testId={`catalog-access-${level}`}
    />
  );
}
