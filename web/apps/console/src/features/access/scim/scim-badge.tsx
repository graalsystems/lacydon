// SPDX-License-Identifier: Apache-2.0
import { FolderSyncIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { Badge } from '@/components/ui/badge';

/** « SCIM » : un compte ou un groupe posé par l'annuaire du locataire (ADR 0121). Neutre : ce n'est pas un statut. */
export function ScimBadge({ testId = 'scim-badge' }: { testId?: string }) {
  const { t } = useTranslation();
  return (
    <Badge variant="outline" title={t('access.scim.badgeHint')} data-testid={testId}>
      <FolderSyncIcon aria-hidden />
      {t('access.scim.badge')}
    </Badge>
  );
}
