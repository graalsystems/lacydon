// SPDX-License-Identifier: Apache-2.0
import type { ReactNode } from 'react';
import { cn } from '@/lib/utils';

/**
 * En-tête de page standard : titre, description, actions à droite. Titre en Geist 300 à 24 px
 * (passe « nuit électrique », 2026-10-02) : la taille porte la hiérarchie, pas la graisse.
 *
 * Le titre garde au moins 20rem : quand les actions ne tiennent pas à côté, elles passent sous lui
 * (2026-11-04 : un bouton de plus dans la vue d'ensemble réduisait le `<h1>` à une largeur nulle,
 * invisible, au lieu de renvoyer les actions à la ligne).
 */
export function PageHeader({
  title,
  description,
  actions,
  meta,
  className,
}: {
  title: ReactNode;
  description?: ReactNode;
  actions?: ReactNode;
  meta?: ReactNode;
  className?: string;
}) {
  return (
    <div className={cn('flex flex-wrap items-start justify-between gap-x-6 gap-y-3', className)}>
      <div className="min-w-0 flex-1 basis-80 space-y-1">
        <div className="flex items-center gap-2.5">
          <h1 className="truncate text-2xl leading-tight font-light text-foreground">{title}</h1>
          {meta}
        </div>
        {description && <p className="text-sm text-muted-foreground">{description}</p>}
      </div>
      {actions && <div className="flex max-w-full flex-wrap items-center justify-end gap-2">{actions}</div>}
    </div>
  );
}
