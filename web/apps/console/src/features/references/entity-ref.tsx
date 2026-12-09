// SPDX-License-Identifier: Apache-2.0
import { Link } from '@tanstack/react-router';
import type { MouseEvent, ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { Tooltip, TooltipContent, TooltipTrigger } from '@/components/ui/tooltip';
import { cn } from '@/lib/utils';
import { isOpaqueId, shortId, type ReferenceKind } from './reference-kinds';
import { useReference, type ReferenceOptions, type ReferenceState } from './use-reference';

type EntityRefProps = ReferenceOptions & {
  tenantId: string;
  kind: ReferenceKind;
  id: string | null | undefined;
  /** Rendu d'une référence absente (`id` vide). Défaut : « — ». */
  empty?: ReactNode;
  className?: string;
};

// Une cellule de tableau peut être cliquable elle-même : le lien ne déclenche pas la ligne.
const stop = (event: MouseEvent) => event.stopPropagation();

const hasSpace = (value: string) => /\s/u.test(value);

/**
 * Une référence vers un autre objet de la console : son NOM, et un lien vers sa page. Résolue par
 * les requêtes de la ressource (`use-reference.ts`, une seule requête par liste quel que soit le
 * nombre de lignes). Non résolue (chargement, droit de lecture absent, objet supprimé) : l'identifiant
 * court en chasse fixe, l'identifiant entier en infobulle et à copier — jamais une erreur.
 */
export function EntityRef({ tenantId, kind, id, empty, className, ...options }: EntityRefProps) {
  const reference = useReference(tenantId, kind, id, options);
  return <EntityRefView reference={reference} kind={kind} empty={empty} className={className} />;
}

/** Le rendu seul, pour un écran qui a déjà résolu la référence (et pour les tests). */
export function EntityRefView({
  reference,
  kind,
  empty,
  className,
}: {
  reference: ReferenceState;
  kind: ReferenceKind;
  empty?: ReactNode;
  className?: string | undefined;
}) {
  if (reference.status === 'empty')
    return <span className={cn('text-muted-foreground', className)}>{empty ?? '—'}</span>;
  if (reference.status === 'found' && reference.name) {
    if (!reference.href) return <span className={className}>{reference.name}</span>;
    return (
      <Link
        to={reference.href}
        onClick={stop}
        className={cn(
          'text-foreground underline decoration-muted-foreground/60 underline-offset-2 hover:text-signal-text hover:decoration-signal-text',
          className,
        )}
        data-reference={kind}
        data-reference-id={reference.id}
      >
        {reference.name}
      </Link>
    );
  }
  return (
    <ReferenceFallback
      id={reference.id}
      kind={kind}
      pending={reference.status === 'pending'}
      missing={reference.status === 'unresolved' && reference.missing}
      href={reference.status === 'found' ? reference.href : undefined}
      className={className}
    />
  );
}

/**
 * Repli : un identifiant lisible (`idn_agent_mcp`, un nom hérité du legacy) s'affiche tel quel ; un
 * identifiant opaque (UUID…) en 8 caractères, avec l'identifiant entier en infobulle et un clic qui
 * le copie. Un objet trouvé mais sans nom garde son lien.
 */
function ReferenceFallback({
  id,
  kind,
  pending,
  missing,
  href,
  className,
}: {
  id: string;
  kind: ReferenceKind;
  pending: boolean;
  missing: boolean;
  href: string | undefined;
  className?: string | undefined;
}) {
  const { t } = useTranslation();
  const kindLabel = t(`references.kinds.${kind}`);
  const label = shortId(id);
  const mono = !hasSpace(id);
  const tone = cn(mono && 'font-mono text-2xs', 'text-muted-foreground', className);

  if (href)
    return (
      <Link
        to={href}
        onClick={stop}
        className={cn(tone, 'underline underline-offset-2 hover:text-signal-text')}
        title={id}
        data-reference={kind}
        data-reference-id={id}
      >
        {label}
      </Link>
    );

  // Un identifiant lisible n'a rien à cacher : ni infobulle, ni bouton.
  if (!isOpaqueId(id))
    return (
      <span className={tone} aria-busy={pending || undefined} data-reference={kind} data-reference-id={id}>
        {label}
      </span>
    );

  const copy = async (event: MouseEvent) => {
    event.stopPropagation();
    try {
      await navigator.clipboard.writeText(id);
      toast.success(t('references.copied'));
    } catch {
      toast.error(t('common.copyFailed'));
    }
  };
  return (
    <Tooltip>
      <TooltipTrigger asChild>
        <button
          type="button"
          onClick={(event) => void copy(event)}
          className={cn(tone, 'cursor-copy rounded-sm')}
          aria-label={t('references.copyLabel', { kind: kindLabel, id })}
          aria-busy={pending || undefined}
          data-reference={kind}
          data-reference-id={id}
        >
          {label}
        </button>
      </TooltipTrigger>
      <TooltipContent>
        <span className="flex flex-col gap-0.5">
          <span>{missing ? t('references.missing', { kind: kindLabel }) : kindLabel}</span>
          <span className="font-mono">{id}</span>
        </span>
      </TooltipContent>
    </Tooltip>
  );
}

/**
 * Le nom d'une référence, en texte seul (fil d'Ariane, titre) : pas de lien, pas de bouton. Repli :
 * l'identifiant court en chasse fixe, l'identifiant entier en `title`.
 */
export function EntityName({
  tenantId,
  kind,
  id,
  ...options
}: ReferenceOptions & { tenantId: string; kind: ReferenceKind; id: string }) {
  const reference = useReference(tenantId, kind, id, { prefer: 'one', ...options });
  if (reference.status === 'found' && reference.name) return <>{reference.name}</>;
  return (
    <span className={cn(!hasSpace(id) && 'font-mono text-xs')} title={id}>
      {shortId(id)}
    </span>
  );
}
