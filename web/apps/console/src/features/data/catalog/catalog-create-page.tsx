// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { PageHeader, ResourceForm } from '@/components/patterns';
import {
  catalogKeys,
  childLevel,
  childPath,
  consoleHref,
  createCatalogEntry,
  entrySegment,
  parentHref,
  segmentOf,
  type CatalogParent,
  type ContractCatalogEntry,
} from './catalog-api';
import { useCatalogCreateGuard } from './catalog-guards';
import { createDefaults, createFields, createSchema, toCreatePayload } from './catalog-forms';
import { CatalogTrail } from './catalog-detail-page';

/**
 * Catalogue — création d'une couche, d'une base, d'une table ou d'un champ. Le legacy créait une
 * couche dans une modale de la liste ; ici chaque niveau a sa route `…/new` (même formulaire,
 * champs du niveau), et la création ouvre l'entrée créée.
 */
export function CatalogCreatePage({ tenantId, parent }: { tenantId: string; parent: CatalogParent }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const level = childLevel(parent);
  const guard = useCatalogCreateGuard(tenantId, parent);

  const create = useMutation({
    mutationFn: (payload: Record<string, unknown>) => createCatalogEntry(parent, payload),
    onSuccess: async (created: ContractCatalogEntry) => {
      toast.success(t('data.catalog.created', { name: created.name ?? created.technical_name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: catalogKeys.all(tenantId) });
      const segment = segmentOf(created);
      await navigate({
        to: segment ? consoleHref(tenantId, childPath(parent, segment)) : parentHref(tenantId, parent),
      });
    },
  });

  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader
        title={t(`data.catalog.new.${level}`)}
        description={t(`data.catalog.newSubtitle.${level}`, { parent: parent ? entrySegment(parent) : '' })}
        {...(parent ? { meta: <CatalogTrail tenantId={tenantId} path={parent} /> } : {})}
      />
      <ResourceForm
        mode="create"
        schema={createSchema(level)}
        fields={createFields(level, t)}
        initialValues={createDefaults(level)}
        toPayload={(values) => toCreatePayload(level, values)}
        onCreate={(payload) => create.mutateAsync(payload as Record<string, unknown>)}
        onCancel={() => void navigate({ to: parentHref(tenantId, parent) })}
        permission={guard}
        testId={`catalog-${level}-form`}
      />
    </div>
  );
}
