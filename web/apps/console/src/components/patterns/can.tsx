// SPDX-License-Identifier: Apache-2.0
import { cloneElement, isValidElement, type ReactElement, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Tooltip, TooltipContent, TooltipTrigger } from '@/components/ui/tooltip';
import { usePermission, type PermissionVerdict, type ResourceRef } from './permissions';

/**
 * Pattern `Can` — le SEUL moyen autorisé de conditionner une action aux droits.
 *
 * Deux modes, jamais un troisième :
 *   - `hide` (défaut) : l'action n'existe pas dans le DOM. Pour ce qui n'a aucun sens sans le droit
 *     (un onglet, une entrée de menu destructrice).
 *   - `disable` : l'action reste visible mais **non cliquable**, avec une infobulle qui dit pourquoi.
 *     Pour ce qui doit rester découvrable (le bouton principal d'un écran).
 *
 * Dans les deux cas, tant que la vérification n'a pas répondu, l'action n'est pas cliquable.
 * C'est l'invariant : on ne laisse jamais partir un clic qui finira en 403.
 *
 * `children` peut aussi être une fonction `(verdict) => ReactNode` quand l'écran doit décider
 * lui-même (afficher une explication à la place d'un panneau, par exemple).
 */
export function Can({
  permission,
  resource,
  mode = 'hide',
  fallback = null,
  children,
}: {
  permission: string;
  resource: ResourceRef;
  mode?: 'hide' | 'disable';
  fallback?: ReactNode;
  children: ReactNode | ((verdict: PermissionVerdict) => ReactNode);
}) {
  const { t } = useTranslation();
  const verdict = usePermission(permission, resource);

  if (typeof children === 'function') return <>{children(verdict)}</>;
  if (verdict.allowed) return <>{children}</>;
  if (mode === 'hide') return <>{fallback}</>;

  const reason = verdict.pending ? t('patterns.permissions.checking') : t('patterns.permissions.denied');
  const disabled = isValidElement(children) ? (
    cloneElement(children as ReactElement<Record<string, unknown>>, {
      disabled: true,
      'aria-disabled': true,
      tabIndex: -1,
    })
  ) : (
    <span aria-disabled="true" className="pointer-events-none opacity-50">
      {children}
    </span>
  );

  return (
    <Tooltip>
      <TooltipTrigger asChild>
        <span data-permission-denied={permission} className="inline-flex cursor-not-allowed">
          {disabled}
        </span>
      </TooltipTrigger>
      <TooltipContent>{reason}</TooltipContent>
    </Tooltip>
  );
}
