// SPDX-License-Identifier: Apache-2.0
import { useTranslation } from 'react-i18next';
import { isQuotaScope } from './quotas-api';

/**
 * D'où vient le plafond (décision D6) : défaut de la plateforme, offre, ou fixé pour l'organisation par
 * l'administrateur de la plateforme. Une portée inconnue s'affiche telle quelle, jamais traduite au hasard.
 */
export function QuotaScope({ scope }: { scope: string | undefined }) {
  const { t } = useTranslation();
  if (!isQuotaScope(scope)) {
    return <span className="text-muted-foreground">{scope || '—'}</span>;
  }
  return (
    <span
      className="text-muted-foreground"
      title={t(`admin.quotas.scopeHints.${scope}`)}
      data-testid={`quota-scope-${scope}`}
    >
      {t(`admin.quotas.scopes.${scope}`)}
    </span>
  );
}
