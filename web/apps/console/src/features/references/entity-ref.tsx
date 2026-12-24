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
  /** Rendering of an absent reference (empty `id`). Default: "—". */
  empty?: ReactNode;
  className?: string;
};

// A table cell can be clickable itself: the link does not trigger the row.
const stop = (event: MouseEvent) => event.stopPropagation();

const hasSpace = (value: string) => /\s/u.test(value);

/**
 * A reference to another console object: its NAME, and a link to its page. Resolved by
 * the requests of the resource (`use-reference.ts`, a single request per list whatever the
 * number of rows). Unresolved (loading, no read permission, deleted object): the short id
 * in monospace, the full id as tooltip and to copy — never an error.
 */
export function EntityRef({ tenantId, kind, id, empty, className, ...options }: EntityRefProps) {
  const reference = useReference(tenantId, kind, id, options);
  return <EntityRefView reference={reference} kind={kind} empty={empty} className={className} />;
}

/** The rendering alone, for a screen that has already resolved the reference (and for tests). */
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
 * Fallback: a readable id (`idn_agent_mcp`, a name inherited from the legacy) is shown as is; an
 * opaque id (UUID…) as 8 characters, with the full id as tooltip and a click that
 * copies it. An object found but without a name keeps its link.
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

  // A readable id has nothing to hide: no tooltip, no button.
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
 * The name of a reference, as text only (breadcrumb, title): no link, no button. Fallback:
 * the short id in monospace, the full id in `title`.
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
