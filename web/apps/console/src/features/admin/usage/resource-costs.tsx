// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { ResourceState, classifyError } from '@/components/patterns';
import { BillingRule } from './cost-overview';
import { costStatsQuery, type CostDimension } from './usage-api';
import { costTotal, DEFAULT_PERIOD, formatMoney, rangeOf } from './usage-model';

/**
 * Onglet Coûts d'une ressource (job, workflow) : le coût de la ressource sur la période par défaut
 * de l'écran Usage. Jusqu'au 2026-10-05 ces onglets envoyaient `for=job:<id>`, que le backend
 * refuse (400) — ils passent désormais par `costStatsQuery`, comme l'écran Usage.
 * Lire les coûts exige le droit de lire la ressource : un 403 rend « accès refusé » traduit.
 */
export function ResourceCosts({
  tenantId,
  dimension,
  testId,
}: {
  tenantId: string;
  dimension: CostDimension;
  testId: string;
}) {
  const { t, i18n } = useTranslation();
  // Période figée au montage : un `new Date()` à chaque rendu changerait la clé de requête.
  const range = useMemo(() => rangeOf(DEFAULT_PERIOD, new Date()), []);
  const costs = useQuery(costStatsQuery(tenantId, dimension, range));
  if (costs.isPending) return <ResourceState kind="loading" rows={2} />;
  if (costs.error) return <ResourceState kind={classifyError(costs.error)} />;
  const { amount, currency } = costTotal(costs.data);
  if (amount === 0)
    return (
      <ResourceState
        kind="empty"
        description={t('admin.usage.resourceCost.empty', { count: DEFAULT_PERIOD })}
      />
    );
  return (
    <dl className="space-y-1" data-testid={testId}>
      <dt className="text-control text-muted-foreground">
        {t('admin.usage.resourceCost.title', { count: DEFAULT_PERIOD })}
      </dt>
      <dd className="text-body font-medium text-foreground tabular-nums">
        {formatMoney(amount, currency, i18n.language)}
      </dd>
      <dd>
        <BillingRule tenantId={tenantId} testId={`${testId}-rule`} />
      </dd>
    </dl>
  );
}
