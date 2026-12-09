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
 * « Toujours une méthode » (2026-11-06) : bandeau persistant des écrans de facturation quand le locataire n'a
 * AUCUN moyen de paiement valide. Il ne dit rien pendant le chargement ni sur un refus (la page montre déjà
 * « accès refusé ») : seulement quand la liste est lue et vide, ou sans moyen valide.
 *
 * L'appel à l'action (ajouter un moyen) est gardé par `/tenant/admin`, comme le geste ; un `Button` qui
 * navigue, pas un lien (`Can mode="disable"` ne désarme pas une ancre). L'administrateur de la PLATEFORME a
 * en plus « Poser un essai ». Le refus des runs d'un locataire sans moyen de paiement n'est PAS appliqué par
 * le backend : le bandeau prévient, il n'annonce aucun blocage.
 */
export function PaymentMethodBanner({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const { isPlatformAdmin } = usePlatformAdmin();
  const guard = billingGuard(tenantId);
  // Sans `/tenant/admin`, la liste répondrait 403 : on ne la demande pas (aucune erreur réseau en console).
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

/** Une liste de facturation sous son bandeau : le bandeau en tête, la liste prend le reste de la hauteur. */
export function BillingFrame({ tenantId, children }: { tenantId: string; children: ReactNode }) {
  return (
    <div className="flex h-full min-h-0 flex-col">
      <PaymentMethodBanner tenantId={tenantId} />
      <div className="min-h-0 flex-1">{children}</div>
    </div>
  );
}
