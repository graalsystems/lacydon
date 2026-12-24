// SPDX-License-Identifier: Apache-2.0
// Re-export of the design system (@graalsystems/react), except `TabsList`: here it scrolls inside itself
// when its tabs do not fit (a phone). The console imports (`@/components/ui/tabs`) do not change.
import { TabsList as SystemTabsList } from '@graalsystems/react/tabs';
import { useLayoutEffect, useRef, type ComponentProps } from 'react';
import { cn } from '@/lib/utils';
import { scrollableTabs } from './scrollable-tabs';

export * from '@graalsystems/react/tabs';

export function TabsList({ className, ...props }: Omit<ComponentProps<typeof SystemTabsList>, 'ref'>) {
  const ref = useRef<HTMLDivElement>(null);
  useLayoutEffect(() => (ref.current ? scrollableTabs(ref.current) : undefined), []);
  return (
    <SystemTabsList
      ref={ref}
      className={cn(
        'max-w-full',
        // Only while something is hidden: a list whose tabs all fit is left exactly as the system draws it.
        // The underline of the active tab comes inside the list, which now clips what leaves it.
        'data-overflow:justify-start data-overflow:overflow-x-auto data-overflow:overflow-y-hidden data-overflow:*:flex-none data-overflow:*:after:bottom-0!',
        // A fade on each side that hides tabs.
        'data-more-left:mask-l-from-[calc(100%-2rem)] data-more-right:mask-r-from-[calc(100%-2rem)]',
        className,
      )}
      {...props}
    />
  );
}
