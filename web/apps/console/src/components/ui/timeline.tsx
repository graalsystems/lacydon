// SPDX-License-Identifier: Apache-2.0
import * as React from 'react';
import { cva, type VariantProps } from 'class-variance-authority';
import { cn } from '@/lib/utils';

/**
 * graal (hors CLI shadcn) — chronologie verticale façon « historique d'événements » d'une
 * exécution : un rail de 1 px, un point coloré par état, l'horodatage en mono à gauche du titre.
 *
 * Deux formes :
 *   - `Timeline` + `TimelineItem` : une liste ordonnée (`<ol>`), autonome ;
 *   - `TimelineMarker` : le seul repère (point + rail), à poser dans la première cellule d'un
 *     tableau d'événements — la ligne du tableau reste un `row`, le rail se prolonge d'une ligne à
 *     l'autre. Poser `relative` sur la cellule.
 *
 * La couleur n'est jamais seule : le titre de l'événement dit l'état en toutes lettres.
 */
const markerDot = cva('relative z-10 inline-flex size-2 shrink-0 rounded-full ring-2', {
  variants: {
    tone: {
      neutral: 'bg-muted-foreground ring-background',
      info: 'bg-info ring-background',
      success: 'bg-success ring-background',
      danger: 'bg-danger ring-background',
      warning: 'bg-warning ring-background',
      scheduled: 'bg-scheduled ring-background',
      accent: 'bg-signal ring-background',
    },
  },
  defaultVariants: { tone: 'neutral' },
});

export type TimelineTone = NonNullable<VariantProps<typeof markerDot>['tone']>;

function Timeline({ className, ...props }: React.ComponentProps<'ol'>) {
  return <ol data-slot="timeline" className={cn('relative flex flex-col', className)} {...props} />;
}

function TimelineItem({
  tone,
  time,
  title,
  meta,
  className,
  children,
  ...props
}: Omit<React.ComponentProps<'li'>, 'title'> & {
  tone?: TimelineTone;
  /** Horodatage déjà formaté (rendu en mono). */
  time?: React.ReactNode;
  title: React.ReactNode;
  /** À droite du titre : étape, durée, lien… */
  meta?: React.ReactNode;
}) {
  return (
    <li
      data-slot="timeline-item"
      className={cn(
        'group/timeline relative grid grid-cols-[5.5rem_1rem_1fr] gap-x-3 pb-3 last:pb-0',
        className,
      )}
      {...props}
    >
      <span className="pt-px text-right font-mono text-2xs leading-5 text-muted-foreground tabular-nums">
        {time}
      </span>
      <span className="relative flex justify-center pt-1.5" aria-hidden>
        <span className="absolute top-0 bottom-[-0.75rem] w-0.5 bg-muted-foreground/25 group-first/timeline:top-2 group-last/timeline:bottom-auto group-last/timeline:h-2" />
        <span className={markerDot({ tone })} />
      </span>
      <div className="min-w-0 space-y-1.5">
        <div className="flex min-w-0 flex-wrap items-baseline gap-x-2 leading-5">
          <span className="text-control font-medium text-foreground">{title}</span>
          {meta && <span className="text-2xs text-muted-foreground">{meta}</span>}
        </div>
        {children}
      </div>
    </li>
  );
}

function TimelineMarker({ tone, className }: { tone?: TimelineTone; className?: string }) {
  return (
    <span
      data-slot="timeline-marker"
      aria-hidden
      className={cn('absolute inset-y-0 left-4 flex w-2 items-center justify-center', className)}
    >
      <span className="absolute inset-y-0 w-0.5 bg-muted-foreground/25" />
      <span className={markerDot({ tone })} />
    </span>
  );
}

export { Timeline, TimelineItem, TimelineMarker };
