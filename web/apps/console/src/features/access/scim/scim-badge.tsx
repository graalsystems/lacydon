// SPDX-License-Identifier: Apache-2.0
import { FolderSyncIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { Badge } from '@/components/ui/badge';

/** "SCIM": an account or a group set up by the tenant's directory (ADR 0121). Neutral: it is not a status. */
export function ScimBadge({ testId = 'scim-badge' }: { testId?: string }) {
  const { t } = useTranslation();
  return (
    <Badge variant="outline" title={t('access.scim.badgeHint')} data-testid={testId}>
      <FolderSyncIcon aria-hidden />
      {t('access.scim.badge')}
    </Badge>
  );
}
