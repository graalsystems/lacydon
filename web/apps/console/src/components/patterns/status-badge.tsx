// SPDX-License-Identifier: Apache-2.0
import { cva } from 'class-variance-authority';
import {
  BanIcon,
  CheckIcon,
  ClockIcon,
  RotateCwIcon,
  SkipForwardIcon,
  XIcon,
  type LucideIcon,
} from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { cn } from '@/lib/utils';

export const RUN_STATUSES = [
  'queued',
  'pending',
  'running',
  'succeeded',
  'failed',
  'cancelled',
  'retrying',
  'skipped',
] as const;
export type RunStatus = (typeof RUN_STATUSES)[number];

const badge = cva(
  'inline-flex h-5 shrink-0 items-center gap-1 rounded-full border px-2 text-2xs font-medium whitespace-nowrap',
  {
    variants: {
      tone: {
        neutral: 'border-border bg-surface-2 text-muted-foreground',
        info: 'border-info/25 bg-info-subtle text-info-text',
        success: 'border-success/25 bg-success-subtle text-success-text',
        danger: 'border-danger/25 bg-danger-subtle text-danger-text',
        warning: 'border-warning/25 bg-warning-subtle text-warning-text',
        scheduled: 'border-scheduled/25 bg-scheduled-subtle text-scheduled-text',
      },
    },
  },
);

export type StatusTone = 'neutral' | 'info' | 'success' | 'danger' | 'warning' | 'scheduled';

/**
 * Teinte par état, façon console d'orchestration : en cours = bleu, réussi = vert, échec = rouge,
 * nouvelle tentative = orange, planifié (en file, en attente) = ambre, annulé / ignoré = gris.
 */
export const STATUS_TONES: Record<RunStatus, StatusTone> = {
  queued: 'scheduled',
  pending: 'scheduled',
  running: 'info',
  succeeded: 'success',
  failed: 'danger',
  cancelled: 'neutral',
  retrying: 'warning',
  skipped: 'neutral',
};

/** Une icône par état : la couleur n'est jamais seule (WCAG 1.4.1). `running` garde son point pulsé. */
const ICONS: Record<Exclude<RunStatus, 'running'>, LucideIcon> = {
  queued: ClockIcon,
  pending: ClockIcon,
  succeeded: CheckIcon,
  failed: XIcon,
  cancelled: BanIcon,
  retrying: RotateCwIcon,
  skipped: SkipForwardIcon,
};

/**
 * Pattern StatusBadge : seul composant autorisé pour afficher un statut de run/job. Pastille
 * arrondie, teintée par état, avec icône. RUNNING = point bleu pulsé (animation coupée si
 * prefers-reduced-motion). Warning = orange, planifié = ambre.
 */
export function StatusBadge({ status, className }: { status: RunStatus; className?: string }) {
  const { t } = useTranslation();
  const tone = STATUS_TONES[status];
  return (
    <span className={cn(badge({ tone }), className)} data-status={status}>
      {status === 'running' ? (
        <span className="relative mx-0.5 inline-flex size-1.5 shrink-0 rounded-full bg-info" aria-hidden>
          <span className="absolute inset-0 animate-pulse-dot rounded-full bg-info motion-reduce:hidden" />
        </span>
      ) : (
        <StatusIcon status={status} />
      )}
      {t(`status.${status}`)}
    </span>
  );
}

function StatusIcon({ status }: { status: Exclude<RunStatus, 'running'> }) {
  const Icon = ICONS[status];
  return <Icon className="size-3 shrink-0" strokeWidth={2.5} aria-hidden />;
}
