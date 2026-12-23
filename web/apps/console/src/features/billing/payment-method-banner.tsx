// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { GiftIcon, PlusIcon, TriangleAlertIcon } from 'lucide-react';
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { usePlatformAdmin } from '@/auth/use-platform-admin';
import { Can, usePermission } from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { paymentMethodsQuery } from './billing-api';
import { billingHref } from './billing-href';
import { missingPaymentMethod } from './billing-model';
import { billingGuard } from './billing-shared';

/**
 * "Always a method" (2026-11-06): persistent banner of the billing screens when the tenant has
 * NO valid payment method. It says nothing while loading or on a refusal (the page already shows
 * "access denied"): only when the list has been read and is empty, or has no valid method.
 *
 * The call to action (add a method) is guarded by `/tenant/admin`, like the action; a `Button` that
 * navigates, not a link (`Can mode="disable"` does not disarm an anchor). The PLATFORM administrator also has
 * "Set a trial". Refusing the runs of a tenant without a payment method is NOT applied by
 * the backend: the banner warns, it announces no blocking.
 */
export function PaymentMethodBanner({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const { isPlatformAdmin } = usePlatformAdmin();
  const guard = billingGuard(tenantId);
  // Without `/tenant/admin`, the list would answer 403: we do not request it (no network error in the console).
  const access = usePermission(guard.permission, guard.resource);
  const methods = useQuery({ ...paymentMethodsQuery(tenantId), enabled: access.allowed || isPlatformAdmin });
  const missing = missingPaymentMethod(methods.data);
  if (!missing) return null;
  return (
    <div className="px-6 pt-4">
      <div
        role="alert"
        className="flex flex-wrap items-start gap-3 rounded-xl border border-warning/40 bg-warning-subtle px-4 py-3"
        data-testid="payment-method-banner"
        data-missing={missing}
      >
        <TriangleAlertIcon className="mt-0.5 size-4 shrink-0 text-warning-text" aria-hidden />
        <div className="min-w-0 flex-1 space-y-0.5">
          <p className="text-sm font-medium text-foreground">{t(`billing.banner.${missing}.title`)}</p>
          <p className="text-2xs leading-relaxed text-muted-foreground">
            {t(`billing.banner.${missing}.description`)}
          </p>
        </div>
        <div className="flex flex-wrap items-center gap-2">
          {isPlatformAdmin && (
            <Button
              variant="outline"
              size="sm"
              onClick={() =>
                void navigate({ to: billingHref.newPaymentMethod(tenantId), search: { kind: 'trial' } })
              }
              data-testid="payment-method-banner-trial"
            >
              <GiftIcon />
              {t('billing.banner.trial')}
            </Button>
          )}
          <Can {...billingGuard(tenantId)} mode="disable">
            <Button
              size="sm"
              onClick={() => void navigate({ to: billingHref.newPaymentMethod(tenantId) })}
              data-testid="payment-method-banner-add"
            >
              <PlusIcon />
              {t('billing.banner.add')}
            </Button>
          </Can>
        </div>
      </div>
    </div>
  );
}

/** A billing list under its banner: the banner at the top, the list takes the rest of the height. */
export function BillingFrame({ tenantId, children }: { tenantId: string; children: ReactNode }) {
  return (
    <div className="flex h-full min-h-0 flex-col">
      <PaymentMethodBanner tenantId={tenantId} />
      <div className="min-h-0 flex-1">{children}</div>
    </div>
  );
}
