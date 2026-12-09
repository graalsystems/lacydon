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
import { errorReference } from './errors';
import { ProblemReference } from './problem-reference';

/**
 * Les six états qu'un écran ne doit JAMAIS réécrire à la main : chargement, vide, aucun résultat
 * après filtrage, sans droits, introuvable, fonction indisponible (501 `feature_disabled`), erreur.
 *
 * Tous les patterns les rendent par ici : un écran de portage n'a ni squelette ni message d'erreur
 * à écrire. Les couleurs sortent exclusivement des tokens — correct en « Or », « Ultraviolet » et
 * « Signal », en clair comme en sombre.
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

/** Un 501 n'est pas une panne : ton neutre, pas de rouge, pas de « Réessayer ». */
const TONES: Record<Exclude<ResourceStateKind, 'loading'>, string> = {
  empty: 'bg-surface-2 text-muted-foreground',
  'no-results': 'bg-surface-2 text-muted-foreground',
  forbidden: 'bg-warning-subtle text-warning-text',
  'not-found': 'bg-surface-2 text-muted-foreground',
  unavailable: 'bg-surface-2 text-muted-foreground',
  // 503/504 : passager, ni rouge ni neutre — l'avertissement, comme un refus de droit.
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
 * `title` / `description` acceptent un nœud déjà traduit ; sans eux, le pattern retombe sur les
 * textes génériques de `patterns.states.*` (fr/en).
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
   * Message brut du serveur (`Error.reason`) : affiché en petit, sous la description — SAUF pour un
   * refus de droit ou une base occupée, où le texte traduit est seul (même règle que
   * `problemDescription`) : le `message` du contrat y est de l'anglais technique (« You need at one
   * of the following action: /tenant/admin »), pas une information pour l'utilisateur.
   */
  detail?: string | undefined;
  /**
   * L'échec lui-même (facultatif) : sur une erreur serveur (5xx hors 501) qui porte un `traceId`,
   * l'état affiche « Référence : xxxxxxxx » et un bouton copier (`ProblemReference`). Sans lui, ou
   * tant que l'API ne pose pas la référence, rien ne change.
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
  const shownDetail = kind === 'forbidden' || kind === 'busy' ? undefined : detail;
  const reference = errorReference(error);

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
        <p className="text-body font-medium text-foreground">{title ?? t(`patterns.states.${kind}.title`)}</p>
        <p className="text-control text-muted-foreground">
          {description ?? t(`patterns.states.${kind}.description`)}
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
