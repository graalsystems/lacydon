// SPDX-License-Identifier: Apache-2.0
import { Link } from '@tanstack/react-router';
import { MoreHorizontalIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Button } from '@/components/ui/button';
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu';
import { cn } from '@/lib/utils';
import type { Crumb } from './types';

const NAME = 'break-all whitespace-normal';

/**
 * The "…" of a folded path: the hidden steps, whole and in order, then the last one when it is cut, so
 * that no name depends on a hover.
 */
export function HiddenSteps({ crumbs, isCut }: { crumbs: Crumb[]; isCut: () => boolean }) {
  const { t } = useTranslation();
  const [cut, setCut] = useState(false);
  const last = crumbs.at(-1);
  return (
    <DropdownMenu onOpenChange={(open) => open && setCut(isCut())}>
      <DropdownMenuTrigger asChild>
        <Button variant="ghost" size="icon-sm" aria-label={t('topbar.showHiddenSteps')}>
          <MoreHorizontalIcon />
        </Button>
      </DropdownMenuTrigger>
      <DropdownMenuContent align="start" className="w-64">
        {crumbs.slice(0, -1).map((crumb, index) =>
          crumb.href ? (
            <DropdownMenuItem key={index} asChild>
              <Link to={crumb.href} className={cn(NAME, crumb.mono && 'font-mono text-xs')}>
                {crumb.label}
              </Link>
            </DropdownMenuItem>
          ) : (
            <DropdownMenuItem key={index} disabled className={cn(NAME, crumb.mono && 'font-mono text-xs')}>
              {crumb.label}
            </DropdownMenuItem>
          ),
        )}
        {cut && last && (
          <DropdownMenuItem
            disabled
            aria-current="page"
            className={cn(NAME, 'font-medium', last.mono && 'font-mono text-xs')}
          >
            {last.label}
          </DropdownMenuItem>
        )}
      </DropdownMenuContent>
    </DropdownMenu>
  );
}
