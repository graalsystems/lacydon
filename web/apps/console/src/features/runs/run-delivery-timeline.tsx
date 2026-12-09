// SPDX-License-Identifier: Apache-2.0
import { CheckIcon, CircleIcon, TriangleAlertIcon, XIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { formatRelative } from '@/lib/format';
import { cn } from '@/lib/utils';
import {
  deliveryState,
  deliveryView,
  isKnownReason,
  type ContractRunDelivery,
  type StepState,
} from './run-delivery';

const STEP_TONE: Record<StepState, string> = {
  done: 'border-success/40 bg-success-subtle text-success-text',
  current: 'border-info/40 bg-info-subtle text-info-text',
  failed: 'border-danger/40 bg-danger-subtle text-danger-text',
  todo: 'border-border bg-surface-1 text-muted-foreground',
};

function StepIcon({ state }: { state: StepState }) {
  if (state === 'done') return <CheckIcon className="size-3" aria-hidden />;
  if (state === 'failed') return <XIcon className="size-3" aria-hidden />;
  if (state === 'current')
    return <span className="size-1.5 rounded-full bg-info motion-safe:animate-pulse" aria-hidden />;
  return <CircleIcon className="size-2" aria-hidden />;
}

/**
 * Frise de livraison d'un run sur un device en mode agent (ADR 0085, « Le parcours », geste 4) :
 * en file → envoyé → accepté → en cours → terminé, ou l'échec (refusé, expiré, retiré) avec sa
 * raison traduite. Rien n'est rendu pour un run sans `delivery` (cluster, device `kubeconfig`).
 * La couleur n'est jamais seule : icône et libellé disent l'état (WCAG 1.4.1).
 */
export function RunDeliveryTimeline({
  delivery,
  runStatus,
}: {
  delivery: ContractRunDelivery | undefined;
  runStatus: string | undefined;
}) {
  const { t, i18n } = useTranslation();
  const state = deliveryState(delivery);
  if (!state) return null;
  const view = deliveryView(state, runStatus);
  const reason = delivery?.reason;
  return (
    <section
      className="space-y-3 rounded-lg border bg-surface-1 px-4 py-3"
      aria-labelledby="run-delivery-title"
      data-testid="run-delivery"
      data-state={state}
    >
      <div className="flex flex-wrap items-baseline justify-between gap-2">
        <h2 id="run-delivery-title" className="text-control font-medium text-foreground">
          {t('admin.devices.delivery.title')}
        </h2>
        {delivery?.at && (
          <span className="text-2xs text-muted-foreground">
            {t('admin.devices.delivery.at', {
              state: t(`admin.devices.delivery.states.${state}`),
              time: formatRelative(new Date(delivery.at), new Date(), i18n.language),
            })}
          </span>
        )}
      </div>
      <ol className="flex flex-wrap items-center gap-x-1 gap-y-2" data-testid="run-delivery-steps">
        {view.steps.map((step, index) => (
          <li
            key={step.id}
            className="flex items-center gap-1"
            data-step={step.id}
            data-step-state={step.state}
            {...(step.state === 'current' ? { 'aria-current': 'step' as const } : {})}
          >
            {index > 0 && (
              <span
                className={cn(
                  'h-px w-4 sm:w-6',
                  step.state === 'todo' ? 'bg-border' : 'bg-muted-foreground/50',
                )}
                aria-hidden
              />
            )}
            <span
              className={cn(
                'inline-flex h-6 items-center gap-1.5 rounded-full border px-2.5 text-2xs font-medium',
                STEP_TONE[step.state],
              )}
            >
              <StepIcon state={step.state} />
              {t(`admin.devices.delivery.steps.${step.id}`)}
              <span className="sr-only">
                {' — '}
                {t(`admin.devices.delivery.stepState.${step.state}`)}
              </span>
            </span>
          </li>
        ))}
      </ol>
      {view.failure && (
        <p
          className="flex items-start gap-2 rounded-md border border-danger/30 bg-danger-subtle px-3 py-2 text-control text-danger-text"
          data-testid="run-delivery-failure"
        >
          <TriangleAlertIcon className="mt-0.5 size-4 shrink-0" aria-hidden />
          <span className="space-y-0.5">
            <span className="block">{t(`admin.devices.delivery.failure.${view.failure}`)}</span>
            {reason && (
              <span className="block text-2xs" data-testid="run-delivery-reason">
                {isKnownReason(reason)
                  ? t(`admin.devices.delivery.reasons.${reason}`)
                  : t('admin.devices.delivery.otherReason')}{' '}
                <code className="font-mono">{reason}</code>
              </span>
            )}
          </span>
        </p>
      )}
    </section>
  );
}
