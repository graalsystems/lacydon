// SPDX-License-Identifier: Apache-2.0
import type { ApiError, JsonPatchOperation } from '@graal/api';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link, useNavigate } from '@tanstack/react-router';
import { BookAIcon, PlusIcon, Trash2Icon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import {
  asPage,
  Can,
  errorCode,
  errorDetail,
  PageHeader,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  ResourceState,
  type DetailTab,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { ConfirmDialog } from '@/features/security/confirm-dialog';
import { formatRelative } from '@/lib/format';
import { DefinitionList, DefinitionRow } from '../definition';
import { formatDate } from '../format';
import { ServerSearch } from '../server-search';
import { consoleHref } from './catalog-api';
import { PrincipalLabel } from './catalog-governance-view';
import { usePrincipalOptions } from './use-principal-options';
import {
  createGlossaryTerm,
  deleteGlossaryTerm,
  glossaryHref,
  glossaryKeys,
  glossaryTermAssetsQuery,
  glossaryTermQuery,
  glossaryTermsQuery,
  patchGlossaryTerm,
  isGlossaryTab,
  type GlossaryTab,
  type GlossaryTerm,
  type GlossaryTermAsset,
} from './glossary-api';
import {
  glossaryDefaults,
  glossaryFields,
  glossarySchema,
  toGlossaryEditPayload,
  toGlossaryInput,
} from './glossary-forms';

/**
 * Glossaire métier (2026-10-19, contrat 929e8437) : les termes du locataire, leurs synonymes, leur
 * propriétaire, et les tables et colonnes qui les portent. Lecture `/catalog/read`, écriture
 * `/catalog/edit` sur le locataire. Les liens terme → actif s'écrivent depuis la table (onglet
 * Vue d'ensemble, « Gouvernance ») : le terme ne fait que les montrer.
 */

/** 409 `GLOSSARY_TERM_ALREADY_EXISTS` : rattaché au champ `name`, pas en bandeau. */
function useGlossaryServerErrors() {
  const { t } = useTranslation();
  return (error: ApiError) =>
    error.status === 409 || errorCode(error) === 'GLOSSARY_TERM_ALREADY_EXISTS'
      ? { fields: { name: t('glossary.duplicate') } }
      : {};
}

export function GlossaryListPage({
  tenantId,
  search,
  onSearch,
}: {
  tenantId: string;
  search: string;
  onSearch: (search: string) => void;
}) {
  const { t, i18n } = useTranslation();
  const terms = useQuery(glossaryTermsQuery(tenantId, search));
  const principals = usePrincipalOptions(tenantId);
  const now = new Date();
  const columns: ListColumn<GlossaryTerm>[] = [
    {
      id: 'name',
      header: t('glossary.columns.name'),
      sortValue: (term) => term.name ?? '',
      cell: (term) => (
        <span className="inline-flex items-center gap-1.5 font-medium">
          <BookAIcon className="size-3.5 text-muted-foreground" aria-hidden />
          {term.name}
        </span>
      ),
    },
    {
      id: 'synonyms',
      header: t('glossary.columns.synonyms'),
      cell: (term) =>
        term.synonyms?.length ? (
          <span className="inline-flex flex-wrap gap-1">
            {term.synonyms.map((synonym) => (
              <Badge key={synonym} variant="secondary">
                {synonym}
              </Badge>
            ))}
          </span>
        ) : (
          <span className="text-muted-foreground">—</span>
        ),
    },
    {
      id: 'description',
      header: t('glossary.columns.description'),
      cell: (term) => (
        <span className="block max-w-[28rem] truncate text-muted-foreground">{term.description ?? '—'}</span>
      ),
    },
    {
      id: 'owner',
      header: t('glossary.columns.owner'),
      cell: (term) =>
        term.owner ? (
          <PrincipalLabel principal={term.owner} options={principals} />
        ) : (
          <span className="text-muted-foreground">—</span>
        ),
    },
    {
      id: 'updated',
      header: t('glossary.columns.updated'),
      align: 'end',
      sortValue: (term) => term.updated ?? '',
      cell: (term) => (
        <span className="text-muted-foreground">
          {term.updated ? formatRelative(new Date(term.updated), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];
  return (
    <ResourceListPage<GlossaryTerm>
      title={t('glossary.title')}
      description={t('glossary.subtitle')}
      state={{ isPending: terms.isPending, error: terms.error, data: asPage(terms.data) }}
      columns={columns}
      rowKey={(term) => term.id ?? term.name ?? ''}
      rowHref={(term) => (term.id ? glossaryHref.term(tenantId, term.id) : undefined)}
      serverFilters={
        <ServerSearch
          key={search}
          value={search}
          onSearch={onSearch}
          placeholder={t('glossary.searchPlaceholder')}
          submitLabel={t('catalogSearch.submit')}
          clearLabel={t('catalogSearch.clear')}
          testId="glossary-search"
        />
      }
      defaultSort={{ columnId: 'name', direction: 'asc' }}
      pagination={{ mode: 'client', size: 25 }}
      primaryAction={{
        label: t('glossary.new'),
        icon: PlusIcon,
        to: glossaryHref.create(tenantId),
        permission: '/catalog/edit',
        resource: { type: 'tenant', id: tenantId },
      }}
      empty={{ title: t('glossary.empty.title'), description: t('glossary.empty.description') }}
      testId="glossary-list"
    />
  );
}

export function GlossaryCreatePage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const principals = usePrincipalOptions(tenantId);
  const serverErrors = useGlossaryServerErrors();
  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('glossary.newTitle')} description={t('glossary.newSubtitle')} />
      <ResourceForm
        mode="create"
        schema={glossarySchema}
        fields={glossaryFields(t, principals)}
        initialValues={glossaryDefaults()}
        toPayload={toGlossaryInput}
        onCreate={async (payload) => {
          const created = await createGlossaryTerm(payload as GlossaryTerm);
          toast.success(t('glossary.created', { name: created.name ?? '' }));
          await queryClient.invalidateQueries({ queryKey: glossaryKeys.all(tenantId) });
          await navigate({
            to: created.id ? glossaryHref.term(tenantId, created.id) : glossaryHref.list(tenantId),
          });
        }}
        onCancel={() => void navigate({ to: glossaryHref.list(tenantId) })}
        mapServerError={serverErrors}
        permission={{ permission: '/catalog/edit', resource: { type: 'tenant', id: tenantId } }}
        testId="glossary-form"
      />
    </div>
  );
}

export function GlossaryTermPage({
  tenantId,
  termId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  termId: string;
  tab: GlossaryTab | undefined;
  onTabChange: (tab: GlossaryTab) => void;
}) {
  const { t, i18n } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const term = useQuery(glossaryTermQuery(tenantId, termId));
  const principals = usePrincipalOptions(tenantId);
  const serverErrors = useGlossaryServerErrors();
  const [confirm, setConfirm] = useState(false);
  const data = term.data;
  const name = data?.name ?? termId;
  const remove = useMutation({
    mutationFn: () => deleteGlossaryTerm(termId),
    onSuccess: async () => {
      toast.success(t('glossary.deleted', { name }));
      await navigate({ to: glossaryHref.list(tenantId), replace: true });
      queryClient.removeQueries({ queryKey: glossaryKeys.term(tenantId, termId) });
      await queryClient.invalidateQueries({ queryKey: glossaryKeys.all(tenantId) });
    },
    onError: (error) =>
      toast.error(
        t('glossary.deleteFailed', { detail: errorDetail(error) ?? t('data.common.unknownDetail') }),
      ),
  });
  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('glossary.tabs.summary'),
      content: () => (
        <DefinitionList testId="glossary-summary">
          <DefinitionRow label={t('glossary.fields.description')}>
            <span className="text-muted-foreground">{data?.description ?? '—'}</span>
          </DefinitionRow>
          <DefinitionRow label={t('glossary.fields.synonyms')}>
            {data?.synonyms?.length ? data.synonyms.join(', ') : '—'}
          </DefinitionRow>
          <DefinitionRow label={t('glossary.fields.owner')}>
            <PrincipalLabel principal={data?.owner} options={principals} />
          </DefinitionRow>
          <DefinitionRow label={t('data.common.identifier')}>
            <span className="font-mono text-2xs text-muted-foreground">{data?.id ?? termId}</span>
          </DefinitionRow>
          <DefinitionRow label={t('data.common.created')}>
            {formatDate(data?.created, i18n.language)}
          </DefinitionRow>
          <DefinitionRow label={t('data.common.updated')}>
            {formatDate(data?.updated, i18n.language)}
          </DefinitionRow>
        </DefinitionList>
      ),
    },
    {
      id: 'assets',
      label: t('glossary.tabs.assets'),
      content: () => <GlossaryAssets tenantId={tenantId} termId={termId} />,
    },
    {
      id: 'definition',
      label: t('glossary.tabs.definition'),
      content: () =>
        data ? (
          <div className="max-w-3xl">
            <ResourceForm
              mode="edit"
              original={data}
              schema={glossarySchema}
              fields={glossaryFields(t, principals)}
              initialValues={glossaryDefaults(data)}
              toPayload={(values) => toGlossaryEditPayload(data, values)}
              onPatch={async (operations: JsonPatchOperation[]) => {
                await patchGlossaryTerm(termId, operations);
                toast.success(t('data.common.saved'));
                await queryClient.invalidateQueries({ queryKey: glossaryKeys.all(tenantId) });
              }}
              mapServerError={serverErrors}
              permission={{ permission: '/catalog/edit', resource: { type: 'tenant', id: tenantId } }}
              testId="glossary-definition-form"
            />
          </div>
        ) : (
          <ResourceState kind="loading" rows={3} />
        ),
    },
  ];
  return (
    <>
      <ResourceDetailPage
        title={name}
        description={t('glossary.detailSubtitle')}
        backTo={glossaryHref.list(tenantId)}
        backLabel={t('glossary.title')}
        state={{ isPending: term.isPending, error: term.error, found: !term.isSuccess || Boolean(data?.id) }}
        tabs={tabs}
        activeTab={tab ?? 'summary'}
        onTabChange={(next) => onTabChange(isGlossaryTab(next) ? next : 'summary')}
        actions={
          data?.id ? (
            <Can permission="/catalog/edit" resource={{ type: 'tenant', id: tenantId }} mode="disable">
              <Button
                variant="outline"
                className="text-danger-text"
                onClick={() => setConfirm(true)}
                data-testid="glossary-delete"
              >
                <Trash2Icon />
                {t('glossary.delete')}
              </Button>
            </Can>
          ) : undefined
        }
        testId="glossary-term-detail"
      />
      <ConfirmDialog
        open={confirm}
        onOpenChange={setConfirm}
        title={t('glossary.delete')}
        description={t('glossary.confirmDelete', { name })}
        confirmLabel={t('glossary.delete')}
        pending={remove.isPending}
        onConfirm={() => remove.mutate(undefined, { onSettled: () => setConfirm(false) })}
        testId="glossary-delete-dialog"
      />
    </>
  );
}

/** Les tables et colonnes qui portent le terme — chacune ouvre sa page du catalogue. */
function GlossaryAssets({ tenantId, termId }: { tenantId: string; termId: string }) {
  const { t } = useTranslation();
  const assets = useQuery(glossaryTermAssetsQuery(tenantId, termId));
  const href = (asset: GlossaryTermAsset) => {
    if (!asset.layer || !asset.database || !asset.table) return undefined;
    return asset.kind === 'field' && asset.field
      ? consoleHref(tenantId, {
          level: 'field',
          layer: asset.layer,
          database: asset.database,
          table: asset.table,
          field: asset.field,
        })
      : consoleHref(tenantId, {
          level: 'table',
          layer: asset.layer,
          database: asset.database,
          table: asset.table,
        });
  };
  const columns: ListColumn<GlossaryTermAsset>[] = [
    {
      id: 'asset',
      header: t('glossary.assets.columns.asset'),
      sortValue: (asset) => `${asset.table ?? ''}.${asset.field ?? ''}`,
      cell: (asset) => {
        const link = href(asset);
        const label = (
          <span className="font-mono text-xs">
            {asset.field ? `${asset.table}.${asset.field}` : asset.table}
          </span>
        );
        return link ? (
          <Link to={link} className="text-foreground hover:text-signal-text hover:underline">
            {label}
          </Link>
        ) : (
          label
        );
      },
    },
    {
      id: 'kind',
      header: t('glossary.assets.columns.kind'),
      cell: (asset) => (
        <Badge variant="secondary">
          {t(`glossary.assets.kinds.${asset.kind === 'field' ? 'field' : 'table'}`)}
        </Badge>
      ),
    },
    {
      id: 'location',
      header: t('glossary.assets.columns.location'),
      cell: (asset) => (
        <span className="font-mono text-2xs text-muted-foreground">
          {asset.layer} / {asset.database}
        </span>
      ),
    },
    {
      id: 'qualified',
      header: t('glossary.assets.columns.qualifiedName'),
      cell: (asset) => (
        <span className="font-mono text-2xs text-muted-foreground">{asset.qualified_name ?? '—'}</span>
      ),
    },
  ];
  return (
    <ResourceListPage<GlossaryTermAsset>
      title={t('glossary.assets.title')}
      description={t('glossary.assets.description')}
      state={{ isPending: assets.isPending, error: assets.error, data: asPage(assets.data) }}
      columns={columns}
      rowKey={(asset) =>
        `${asset.layer_id ?? asset.layer}|${asset.database}|${asset.table}|${asset.field ?? ''}`
      }
      pagination={{ mode: 'client', size: 25 }}
      empty={{ title: t('glossary.assets.empty.title'), description: t('glossary.assets.empty.description') }}
      testId="glossary-assets"
    />
  );
}
