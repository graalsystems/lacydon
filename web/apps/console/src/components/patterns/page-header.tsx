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
 *
 * Bandeau (2026-12-17, commun avec l'Agentic Platform) : l'en-tête repose sur une aurore très atténuée
 * (`.aurora .aurora-soft`, celle de la page de connexion à 40 %), étendue jusqu'aux bords du contenu. Les
 * pages posent l'en-tête dans un conteneur `px-6 pt-5` (ou `py-5`) : le bandeau est un calque ABSOLU qui
 * déborde de 24 px de chaque côté, de 20 px vers le haut et de 12 px vers le bas (le plus petit écart sous
 * un en-tête, `space-y-3`). Rien ne bouge dans la page ; le calque est transparent hors des voiles de couleur
 * (`bg-transparent` sur le fond `--g-background` de `.aurora`), derrière le texte (`-z-10` dans l'en-tête
 * isolé) : le texte et son contraste sont inchangés. Ses bords s'effacent (masques en bas et sur les côtés) :
 * un voile, pas une boîte, même dans une colonne étroite (`max-w-3xl`).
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
    <div
      className={cn('relative isolate flex flex-wrap items-start justify-between gap-x-6 gap-y-3', className)}
    >
      <div
        aria-hidden
        className="aurora aurora-soft pointer-events-none absolute -inset-x-6 -top-5 -bottom-3 -z-10 bg-transparent mask-x-from-90% mask-b-from-50%"
        data-testid="page-header-band"
      />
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
