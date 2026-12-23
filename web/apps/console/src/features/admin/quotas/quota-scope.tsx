// SPDX-License-Identifier: Apache-2.0
import { useTranslation } from 'react-i18next';
import { isQuotaScope } from './quotas-api';

/**
 * Where the ceiling comes from (decision D6): platform default, offer, or set for the organization by
 * the platform administrator. An unknown scope is displayed as is, never translated at random.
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
