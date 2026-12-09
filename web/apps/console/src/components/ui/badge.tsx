// SPDX-License-Identifier: Apache-2.0
import * as React from 'react';
import { cva, type VariantProps } from 'class-variance-authority';
import { cn } from '@/lib/utils';
import { Slot } from 'radix-ui';

const badgeVariants = cva(
  'group/badge inline-flex h-5 w-fit shrink-0 items-center justify-center gap-1 overflow-hidden rounded-full border border-transparent px-2 py-0.5 text-2xs font-medium whitespace-nowrap transition-all focus-visible:border-ring focus-visible:ring-[3px] focus-visible:ring-ring/50 has-data-[icon=inline-end]:pr-1.5 has-data-[icon=inline-start]:pl-1.5 aria-invalid:border-destructive aria-invalid:ring-destructive/20 dark:aria-invalid:ring-destructive/40 [&>svg]:pointer-events-none [&>svg]:size-3!',
  {
    variants: {
      variant: {
        default: 'bg-primary-subtle text-primary-text [a]:hover:bg-primary/25',
        secondary: 'bg-surface-2 text-muted-foreground [a]:hover:bg-surface-3',
        destructive: 'bg-danger-subtle text-danger-text focus-visible:ring-danger/30',
        success: 'bg-success-subtle text-success-text',
        info: 'bg-info-subtle text-info-text',
        warning: 'bg-warning-subtle text-warning-text',
        scheduled: 'bg-scheduled-subtle text-scheduled-text',
        agent: 'bg-agent-subtle text-agent-text',
        solid: 'bg-primary text-primary-foreground',
        outline: 'border-border text-muted-foreground [a]:hover:bg-surface-2 [a]:hover:text-foreground',
        ghost: 'text-muted-foreground hover:bg-surface-2',
        link: 'text-primary-text underline-offset-4 hover:underline',
      },
    },
    defaultVariants: {
      variant: 'default',
    },
  },
);

function Badge({
  className,
  variant = 'default',
  asChild = false,
  ...props
}: React.ComponentProps<'span'> & VariantProps<typeof badgeVariants> & { asChild?: boolean }) {
  const Comp = asChild ? Slot.Root : 'span';

  return (
    <Comp
      data-slot="badge"
      data-variant={variant}
      className={cn(badgeVariants({ variant }), className)}
      {...props}
    />
  );
}

export { Badge, badgeVariants };
