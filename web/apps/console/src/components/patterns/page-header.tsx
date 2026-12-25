// SPDX-License-Identifier: Apache-2.0
import type { ReactNode } from 'react';
import { cn } from '@/lib/utils';

/**
 * Standard page header: title, description, actions on the right. Title in Geist 300 at 24 px
 * ("electric night" pass, 2026-10-02): size carries the hierarchy, not weight.
 *
 * The title keeps at least 20rem: when the actions do not fit beside it, they go below it
 * (2026-11-04: one more button in the overview reduced the `<h1>` to a zero width,
 * invisible, instead of wrapping the actions).
 *
 * Under `lg` (a phone, or a tablet beside the sidebar) the title has the whole width, on two lines if need
 * be; `meta` goes under it, then the actions.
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
      <div className="min-w-0 flex-1 basis-80 space-y-1 max-lg:basis-full">
        <div className="flex items-center gap-2.5 max-lg:flex-wrap">
          <h1 className="truncate text-2xl leading-tight font-light text-foreground max-lg:line-clamp-2 max-lg:w-full max-lg:wrap-anywhere max-lg:whitespace-normal">
            {title}
          </h1>
          {meta}
        </div>
        {description && <p className="text-sm text-muted-foreground">{description}</p>}
      </div>
      {actions && <div className="flex max-w-full flex-wrap items-center justify-end gap-2">{actions}</div>}
    </div>
  );
}
