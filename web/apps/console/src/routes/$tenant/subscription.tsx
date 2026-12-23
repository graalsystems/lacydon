// SPDX-License-Identifier: Apache-2.0
import { createFileRoute, useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { SubscriptionPage } from '@/features/admin/subscription/subscription-page';
import { asPeriod, DEFAULT_PERIOD, type UsagePeriod } from '@/features/admin/usage/usage-model';
import { ConsoleShell } from '@/features/shell/console-shell';

/**
 * "Subscription" entry (ADR 0089, workstream 5): platform administrator of a `self-hosted` installation.
 * The period lives in the URL (`?period=30`); the default one, 365 days like the backend, is not written.
 */
export const Route = createFileRoute('/$tenant/subscription')({
  validateSearch: (search: Record<string, unknown>): { period?: UsagePeriod } => {
    const period = asPeriod(search['period']);
    return period === DEFAULT_PERIOD ? {} : { period };
  },
  component: SubscriptionRoute,
});

function SubscriptionRoute() {
  const { tenant } = Route.useParams();
  const { period = DEFAULT_PERIOD } = Route.useSearch();
  const navigate = useNavigate({ from: Route.fullPath });
  const { t } = useTranslation();
  return (
    <ConsoleShell
      tenantId={tenant}
      activeItem="subscription"
      crumbs={[{ label: t('nav.items.subscription') }]}
    >
      <SubscriptionPage
        tenantId={tenant}
        period={period}
        onPeriodChange={(next) =>
          void navigate({ search: next === DEFAULT_PERIOD ? {} : { period: next }, replace: true })
        }
      />
    </ConsoleShell>
  );
}
