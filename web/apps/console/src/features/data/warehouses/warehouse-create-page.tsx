// SPDX-License-Identifier: Apache-2.0
import type { ApiError } from '@graal/api';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { PageHeader, ResourceForm, ResourceState } from '@/components/patterns';
import { EphemeralMutations } from '@/features/access/ephemeral-mutations';
import {
  infrastructuresFullQuery,
  instanceTypesFullQuery,
} from '@/features/admin/infrastructures/infrastructure-api';
import { instanceTypeField, managedCatalog, managedServerErrors } from './managed-warehouse';
import { createDataWarehouse, warehouseKeys, type WarehouseInput } from './warehouse-api';
import {
  toWarehousePayload,
  warehouseCreateGuard,
  warehouseDefaults,
  warehouseFields,
  warehouseSchema,
} from './warehouse-forms';

/**
 * Nouvel entrepôt SQL (porting README #74). `POST /datawarehouses` sous `/datawarehouse/create` sur le
 * locataire (`DataWarehouseManager#createDataWarehouse`). Un Trino est DÉDIÉ (ADR 0104) : il exige une
 * infrastructure, comme une base gérée ; sans elle le serveur répondrait 501 `datawarehouse.trino-platform`,
 * et un 501 reste « fonction indisponible » dans le bandeau du formulaire, sans rouge.
 *
 * Le mot de passe d'une base externe est saisi une fois : `EphemeralMutations` évite que la mutation
 * interne de `ResourceForm` le garde 5 min en cache (piège consigné dans `apps/console/CLAUDE.md`), et
 * `createDataWarehouse` est appelé directement, sans `useMutation` de plus.
 *
 * Base GÉRÉE (ADR 0100) : le choix d'infrastructure lit `GET /infrastructures` et `GET /instance-types`.
 * Une lecture refusée ou en échec ne bloque pas le formulaire (les bases existantes restent
 * possibles) : le sélecteur dit alors qu'aucune infrastructure ne peut accueillir une base gérée. Les
 * refus du serveur (`INFRASTRUCTURE_WORKLOAD_UNSUPPORTED`, `MISSING_PARAMETER`…) sont rendus par leur
 * code (`managedServerErrors`) ; un 501 `feature_disabled` reste « fonction indisponible ».
 */
export function WarehouseCreatePage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const infrastructures = useQuery(infrastructuresFullQuery(tenantId));
  const instanceTypes = useQuery(instanceTypesFullQuery(tenantId));
  const catalog = useMemo(
    () => managedCatalog(infrastructures.data, instanceTypes.data),
    [infrastructures.data, instanceTypes.data],
  );
  // Le champ « type d'instance » de la dernière base gérée envoyée : un refus du serveur s'y affiche.
  const [lastManaged, setLastManaged] = useState<string | undefined>(undefined);

  const create = async (payload: unknown) => {
    const input = payload as WarehouseInput;
    setLastManaged(
      'infrastructure_id' in input
        ? instanceTypeField(
            Math.max(
              catalog.selectable.findIndex((item) => item.id === input.infrastructure_id),
              0,
            ),
          )
        : undefined,
    );
    const warehouse = await createDataWarehouse(input);
    toast.success(t('warehouseManage.created', { name: warehouse.name ?? '' }));
    await queryClient.invalidateQueries({ queryKey: warehouseKeys.all(tenantId) });
    await navigate({
      to: warehouse.id ? `/${tenantId}/sql/${encodeURIComponent(warehouse.id)}` : `/${tenantId}/sql`,
    });
  };

  const loading =
    (infrastructures.isPending && !infrastructures.error) ||
    (instanceTypes.isPending && !instanceTypes.error);

  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('warehouseManage.newTitle')} description={t('warehouseManage.newSubtitle')} />
      {loading ? (
        <ResourceState kind="loading" rows={4} />
      ) : (
        <EphemeralMutations>
          <ResourceForm
            mode="create"
            schema={warehouseSchema(t, catalog)}
            fields={warehouseFields(t, catalog)}
            initialValues={warehouseDefaults(catalog)}
            toPayload={(values) => toWarehousePayload(values, catalog)}
            onCreate={create}
            onCancel={() => void navigate({ to: `/${tenantId}/sql` })}
            permission={warehouseCreateGuard(tenantId)}
            mapServerError={(error: ApiError) =>
              lastManaged ? managedServerErrors(t, error, lastManaged) : {}
            }
            testId="warehouse-form"
          />
        </EphemeralMutations>
      )}
    </div>
  );
}
