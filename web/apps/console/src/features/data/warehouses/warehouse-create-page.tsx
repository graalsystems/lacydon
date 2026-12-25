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
  warehouseBlocked,
  warehouseCreateGuard,
  warehouseDefaults,
  warehouseFields,
  warehouseSchema,
} from './warehouse-forms';
import { connectionKindsQuery } from '../connections/connection-api';

/**
 * New SQL warehouse (porting README #74). `POST /datawarehouses` under `/datawarehouse/create` on the
 * tenant (`DataWarehouseManager#createDataWarehouse`). A Trino is DEDICATED (ADR 0104): it requires an
 * infrastructure, like a managed database; without it the server would answer 501
 * `datawarehouse.trino-platform`, and a 501 stays "feature unavailable" in the form banner, without red.
 *
 * The password of an external database is typed once: `EphemeralMutations` prevents the internal
 * mutation of `ResourceForm` from keeping it 5 min in cache (pitfall recorded in `apps/console/CLAUDE.md`), and
 * `createDataWarehouse` is called directly, without an extra `useMutation`.
 *
 * MANAGED database (ADR 0100): the infrastructure choice reads `GET /infrastructures` and
 * `GET /instance-types`. A rejected or failed read does not block the form (existing databases stay
 * possible): the selector then says that no infrastructure can host a managed database. The server's
 * refusals (`INFRASTRUCTURE_WORKLOAD_UNSUPPORTED`, `MISSING_PARAMETER`…) are rendered by their
 * code (`managedServerErrors`); a 501 `feature_disabled` stays "feature unavailable".
 */
export function WarehouseCreatePage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const infrastructures = useQuery(infrastructuresFullQuery(tenantId));
  const instanceTypes = useQuery(instanceTypesFullQuery(tenantId));
  // ADR 0140: refused or unreadable, no declared kind is offered and nothing else is blocked.
  const connectionKinds = useQuery(connectionKindsQuery(tenantId));
  const kinds = connectionKinds.data ?? [];
  const catalog = useMemo(
    () => managedCatalog(infrastructures.data, instanceTypes.data),
    [infrastructures.data, instanceTypes.data],
  );
  // The "instance type" field of the last managed database sent: a server refusal is displayed there.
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
    (instanceTypes.isPending && !instanceTypes.error) ||
    (connectionKinds.isPending && !connectionKinds.error);

  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('warehouseManage.newTitle')} description={t('warehouseManage.newSubtitle')} />
      {loading ? (
        <ResourceState kind="loading" rows={4} />
      ) : (
        <EphemeralMutations>
          <ResourceForm
            mode="create"
            schema={warehouseSchema(t, catalog, kinds)}
            fields={warehouseFields(t, catalog, kinds)}
            initialValues={warehouseDefaults(catalog)}
            toPayload={(values) => toWarehousePayload(values, catalog, kinds)}
            onCreate={create}
            blocked={(values) => warehouseBlocked(t, values, kinds)}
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
