// SPDX-License-Identifier: Apache-2.0
import { cloneElement, isValidElement, type ReactElement, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Tooltip, TooltipContent, TooltipTrigger } from '@/components/ui/tooltip';
import { cn } from '@/lib/utils';
import { useRule, type PermissionRule, type PermissionVerdict, type ResourceRef } from './permissions';

/**
 * `Can` pattern — the ONLY allowed way to make an action depend on permissions.
 *
 * Two modes, never a third:
 *   - `hide` (default): the action does not exist in the DOM. For what makes no sense without the permission
 *     (a tab, a destructive menu entry).
 *   - `disable`: the action stays visible but **not clickable**, with a tooltip that says why.
 *     For what must remain discoverable (the primary button of a screen).
 *
 * In both cases, until the check has answered, the action is not clickable.
 * This is the invariant: we never let through a click that will end in 403.
 *
 * `children` can also be a function `(verdict) => ReactNode` when the screen must decide
 * itself (show an explanation instead of a panel, for example).
 */
export function Can({
  permission,
  resource,
  or,
  and,
  mode = 'hide',
  fallback = null,
  children,
}: {
  permission: string;
  resource: ResourceRef;
  or?: PermissionRule['or'];
  and?: PermissionRule['and'];
  mode?: 'hide' | 'disable';
  fallback?: ReactNode;
  children: ReactNode | ((verdict: PermissionVerdict) => ReactNode);
}) {
  const { t } = useTranslation();
  const verdict = useRule({ permission, resource, or, and });

  if (typeof children === 'function') return <>{children(verdict)}</>;
  if (verdict.allowed) return <>{children}</>;
  if (mode === 'hide') return <>{fallback}</>;

  const reason = verdict.pending ? t('patterns.permissions.checking') : t('patterns.permissions.denied');
  const disabled = isValidElement<Record<string, unknown>>(children) ? (
    cloneElement(children as ReactElement<Record<string, unknown>>, {
      disabled: true,
      'aria-disabled': true,
      tabIndex: -1,
      // `disabled` only styles a <button>. The primary action of most lists is a LINK that looks like a button
      // (`<Button asChild><Link>`): it led nowhere, and still looked like an action one may click.
      className: cn(children.props['className'] as string | undefined, 'pointer-events-none opacity-50'),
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
