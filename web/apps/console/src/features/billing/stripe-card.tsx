// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { CreditCardIcon } from 'lucide-react';
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { classifyError, errorDetail, ResourceState, ResourceStateSkeleton } from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { Spinner } from '@/components/ui/spinner';
import { billingKeys, createPaymentSetup, type PaymentProviderConfiguration } from './billing-api';
import { billingHref } from './billing-href';
import { useCreatePaymentMethod } from './billing-hooks';

/**
 * La carte, quand le fournisseur est Stripe (ADR 0038). Le numéro de carte ne touche JAMAIS graal : il est
 * saisi dans l'élément Stripe.js (une iframe de js.stripe.com), qui confirme le SetupIntent préparé par
 * `POST /stripe/create-setup-intent` ; graal ne reçoit que l'identifiant `pm_…`, relu chez Stripe à
 * l'enregistrement. Stripe.js se charge depuis js.stripe.com — seul chargement que Stripe admet — et la
 * CSP de la console ne s'y ouvre que lorsqu'une clé publiable est configurée.
 */

type CardElement = { mount(target: HTMLElement): void; destroy(): void };
type StripeClient = {
  elements(): { create(type: 'card', options?: Record<string, unknown>): CardElement };
  confirmCardSetup(
    clientSecret: string,
    data: { payment_method: { card: CardElement } },
  ): Promise<{ setupIntent?: { payment_method?: string | { id?: string } }; error?: { message?: string } }>;
};
type StripeFactory = (publishableKey: string) => StripeClient;

declare global {
  interface Window {
    Stripe?: StripeFactory;
  }
}

const STRIPE_JS = 'https://js.stripe.com/v3/';

let loading: Promise<StripeFactory> | null = null;

/** Charge Stripe.js une fois par page. */
function loadStripe(): Promise<StripeFactory> {
  if (window.Stripe) return Promise.resolve(window.Stripe);
  if (!loading) {
    loading = new Promise<StripeFactory>((resolve, reject) => {
      const script = document.createElement('script');
      script.src = STRIPE_JS;
      script.async = true;
      script.onload = () => (window.Stripe ? resolve(window.Stripe) : reject(new Error('Stripe.js')));
      script.onerror = () => {
        loading = null;
        reject(new Error('Stripe.js'));
      };
      document.head.appendChild(script);
    });
  }
  return loading;
}

export function StripeCard({
  tenantId,
  provider,
}: {
  tenantId: string;
  provider: PaymentProviderConfiguration;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const create = useCreatePaymentMethod(tenantId);
  const target = useRef<HTMLDivElement>(null);
  const [client, setClient] = useState<{ stripe: StripeClient; card: CardElement } | null>(null);
  const [loadError, setLoadError] = useState(false);
  const setup = useQuery({
    queryKey: [...billingKeys.provider(tenantId), 'stripe-setup'],
    queryFn: () => createPaymentSetup(),
    staleTime: Number.POSITIVE_INFINITY,
    gcTime: 0,
    retry: false,
    refetchOnWindowFocus: false,
    enabled: Boolean(provider.public_key),
  });
  useEffect(() => {
    if (!provider.public_key || !target.current) return undefined;
    let card: CardElement | null = null;
    let cancelled = false;
    loadStripe()
      .then((factory) => {
        if (cancelled || !target.current || !provider.public_key) return;
        const stripe = factory(provider.public_key);
        card = stripe.elements().create('card', { hidePostalCode: true });
        card.mount(target.current);
        setClient({ stripe, card });
      })
      .catch(() => setLoadError(true));
    return () => {
      cancelled = true;
      card?.destroy();
    };
  }, [provider.public_key, setup.isSuccess]);
  const confirm = useMutation({
    mutationFn: async () => {
      if (!client || !setup.data?.client_secret) throw new Error(t('billing.paymentMethods.stripe.notReady'));
      const result = await client.stripe.confirmCardSetup(setup.data.client_secret, {
        payment_method: { card: client.card },
      });
      if (result.error) throw new Error(result.error.message ?? t('billing.paymentMethods.stripe.refused'));
      const pm = result.setupIntent?.payment_method;
      const id = typeof pm === 'string' ? pm : pm?.id;
      if (!id) throw new Error(t('billing.paymentMethods.stripe.refused'));
      return create.mutateAsync({ details: { type: 'credit_card' }, remote_payment_method_id: id });
    },
    onError: (error) =>
      toast.error(t('billing.paymentMethods.stripe.failed', { detail: errorDetail(error) ?? String(error) })),
  });
  if (!provider.public_key)
    return (
      <div data-testid="stripe-unavailable">
        <ResourceState
          kind="unavailable"
          title={t('billing.paymentMethods.stripe.title')}
          description={t('billing.paymentMethods.stripe.description')}
        />
      </div>
    );
  if (setup.isPending) return <ResourceStateSkeleton rows={2} />;
  if (setup.error)
    return (
      <ResourceState
        kind={classifyError(setup.error)}
        detail={errorDetail(setup.error)}
        error={setup.error}
      />
    );
  if (loadError)
    return (
      <div data-testid="stripe-load-failed">
        <ResourceState kind="unavailable" title={t('billing.paymentMethods.stripe.loadFailed')} />
      </div>
    );
  return (
    <section className="space-y-4 rounded-xl border bg-surface-1 p-4" data-testid="stripe-card">
      <h2 className="inline-flex items-center gap-2 text-sm font-medium text-foreground">
        <CreditCardIcon className="size-4 text-muted-foreground" aria-hidden />
        {t('billing.paymentMethods.stripe.cardTitle')}
      </h2>
      <div
        ref={target}
        className="rounded-md border bg-background px-3 py-2.5"
        data-testid="stripe-card-element"
      />
      <p className="text-2xs leading-relaxed text-muted-foreground">
        {t('billing.paymentMethods.stripe.cardHint')}
      </p>
      <div className="flex justify-end gap-2">
        <Button variant="outline" onClick={() => void navigate({ to: billingHref.paymentMethods(tenantId) })}>
          {t('common.cancel')}
        </Button>
        <Button
          onClick={() => confirm.mutate()}
          disabled={!client || confirm.isPending}
          data-testid="stripe-card-submit"
        >
          {confirm.isPending && <Spinner />}
          {t('billing.paymentMethods.stripe.submit')}
        </Button>
      </div>
    </section>
  );
}
