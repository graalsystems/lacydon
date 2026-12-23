// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { PricingPage } from '@/features/billing/pricing/pricing-page';
import { ConsoleShell } from '@/features/shell/console-shell';

/**
 * "Pricing" (ADR 0089): the per-minute price list (SaaS) or internal rebilling one (self-hosted) and the
 * calculator.
 * Every member of the tenant: `GET /prices`, `GET /instance-types` and `POST /estimations` require no
 * permission.
 */
export const Route = createFileRoute('/$tenant/billing/pricing')({ component: PricingRoute });

function PricingRoute() {
  const { tenant } = Route.useParams();
  const { t } = useTranslation();
  return (
    <ConsoleShell tenantId={tenant} activeItem="pricing" crumbs={[{ label: t('nav.items.pricing') }]}>
      <PricingPage tenantId={tenant} />
    </ConsoleShell>
  );
}
