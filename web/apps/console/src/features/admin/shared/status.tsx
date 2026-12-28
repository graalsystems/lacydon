// SPDX-License-Identifier: Apache-2.0
import { useTranslation } from 'react-i18next';
import { Badge } from '@/components/ui/badge';
import { resourceStatus, STATUS_TONE } from './status-model';

export function ResourceStatusBadge({ status }: { status: string | undefined }) {
  const { t } = useTranslation();
  const known = resourceStatus(status);
  if (!known)
    return (
      <Badge variant="secondary" data-status={status ?? ''}>
        {status && status !== 'unknown' ? status : t('admin.statuses.unknown')}
      </Badge>
    );
  return (
    <Badge variant={STATUS_TONE[known]} data-status={known}>
      {t(`admin.statuses.${known}`)}
    </Badge>
  );
}
