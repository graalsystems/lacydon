// SPDX-License-Identifier: Apache-2.0
import { useTranslation } from 'react-i18next';
import { Badge } from '@/components/ui/badge';
import { warehouseStatus } from './warehouse-model';

const TONE = {
  running: 'success',
  stopped: 'secondary',
  pending: 'info',
  starting: 'info',
  failed: 'destructive',
  unknown: 'secondary',
} as const;

/** Badge d'état d'un entrepôt ; une valeur inconnue du contrat s'affiche telle quelle. */
export function WarehouseStatusBadge({ status }: { status: string | undefined }) {
  const { t } = useTranslation();
  const known = warehouseStatus(status);
  return (
    <Badge variant={TONE[known]} data-status={status ?? ''}>
      {known === 'unknown' && status ? status : t(`data.warehouses.statuses.${known}`)}
    </Badge>
  );
}
