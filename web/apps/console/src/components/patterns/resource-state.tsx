// SPDX-License-Identifier: Apache-2.0
import {
  BanIcon,
  FileQuestionIcon,
  HourglassIcon,
  InboxIcon,
  SearchXIcon,
  ShieldOffIcon,
  TriangleAlertIcon,
  type LucideIcon,
} from 'lucide-react';
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Skeleton } from '@/components/ui/skeleton';
import { cn } from '@/lib/utils';
import { errorReference, idleWarehouse, missingDriver } from './errors';
import { ProblemReference } from './problem-reference';

/**
 * The six states a screen must NEVER rewrite by hand: loading, empty, no results
 * after filtering, no permission, not found, feature unavailable (501 `feature_disabled`), error.
 *
 * All patterns render them through here: a porting screen has neither skeleton nor error message
 * to write. Colors come exclusively from tokens — correct in "Or", "Ultraviolet" and
 * "Signal", in light as in dark.
 */
export type ResourceStateKind =
  'loading' | 'empty' | 'no-results' | 'forbidden' | 'not-found' | 'unavailable' | 'busy' | 'error';

const ICONS: Record<Exclude<ResourceStateKind, 'loading'>, LucideIcon> = {
  empty: InboxIcon,
  'no-results': SearchXIcon,
  forbidden: ShieldOffIcon,
  'not-found': FileQuestionIcon,
  unavailable: BanIcon,
  busy: HourglassIcon,
  error: TriangleAlertIcon,
};

/** A 501 is not an outage: neutral tone, no red, no "Try again". */
const TONES: Record<Exclude<ResourceStateKind, 'loading'>, string> = {
  empty: 'bg-surface-2 text-muted-foreground',
  'no-results': 'bg-surface-2 text-muted-foreground',
  forbidden: 'bg-warning-subtle text-warning-text',
  'not-found': 'bg-surface-2 text-muted-foreground',
  unavailable: 'bg-surface-2 text-muted-foreground',
  // 503/504: transient, neither red nor neutral — the warning, like a permission refusal.
  busy: 'bg-warning-subtle text-warning-text',
  error: 'bg-danger-subtle text-danger-text',
};

export function ResourceStateSkeleton({ rows = 6, className }: { rows?: number; className?: string }) {
  return (
    <div className={cn('space-y-3 p-6', className)} data-testid="resource-loading" aria-busy="true">
      <Skeleton className="h-8 w-64" />
      <div className="space-y-2">
        {Array.from({ length: rows }, (_, index) => (
          <Skeleton key={index} className="h-8 w-full rounded-lg" />
        ))}
      </div>
    </div>
  );
}

/**
 * `title` / `description` accept an already translated node; without them, the pattern falls back to the
 * generic texts of `patterns.states.*` (fr/en).
 */
export function ResourceState({
  kind,
  title,
  description,
  detail,
  error,
  action,
  rows,
  className,
}: {
  kind: ResourceStateKind;
  title?: ReactNode;
  description?: ReactNode;
  /**
   * Raw server message (`Error.reason`): displayed small, under the description — EXCEPT for a
   * permission refusal or a busy database, where the translated text stands alone (same rule as
   * `problemDescription`): the contract `message` is technical English there ("You need at one
   * of the following action: /tenant/admin"), not information for the user.
   */
  detail?: string | undefined;
  /**
   * The failure itself (optional): on a server error (5xx except 501) that carries a `traceId`,
   * the state shows "Référence : xxxxxxxx" and a copy button (`ProblemReference`). Without it, or
   * while the API does not set the reference, nothing changes. A warehouse that does not run gives the
   * state its title and its text (`idleWarehouse`).
   */
  error?: unknown;
  action?: ReactNode;
  rows?: number;
  className?: string;
}) {
  const { t } = useTranslation();

  if (kind === 'loading')
    return <ResourceStateSkeleton {...(rows === undefined ? {} : { rows })} className={className} />;

  const Icon = ICONS[kind];
  const isError = kind === 'error';
  // A missing driver has its own sentence: the server's English text would only repeat it.
  const driver = missingDriver(t, error);
  const shownDetail = kind === 'forbidden' || kind === 'busy' || driver ? undefined : detail;
  const reference = errorReference(error);
  const idle = idleWarehouse(error);

  return (
    <div
      className={cn('flex flex-col items-center justify-center gap-3 px-6 py-14 text-center', className)}
      data-state={kind}
      data-testid={`resource-state-${kind}`}
      {...(isError ? { role: 'alert' as const } : {})}
    >
      <span className={cn('inline-flex size-9 items-center justify-center rounded-xl', TONES[kind])}>
        <Icon className="size-4.5" aria-hidden />
      </span>
      <div className="max-w-md space-y-1">
        <p className="text-body font-medium text-foreground">
          {title ?? t(idle ? `patterns.warehouse.${idle}.title` : `patterns.states.${kind}.title`)}
        </p>
        <p className="text-control text-muted-foreground">
          {description ??
            driver ??
            t(idle ? `patterns.warehouse.${idle}.description` : `patterns.states.${kind}.description`)}
        </p>
        {shownDetail && (
          <p className="pt-1 font-mono text-2xs break-words text-subtle-foreground">{shownDetail}</p>
        )}
        {reference && <ProblemReference traceId={reference} className="pt-1" />}
      </div>
      {action}
    </div>
  );
}
