// SPDX-License-Identifier: Apache-2.0
import type { ReactNode } from 'react';

/** Summary components shared by the screens of the Data area. No hard-coded text. */

/** A "label — value" line of a summary (`<dl>`), same rendering as a job's detail. */
export function DefinitionRow({ label, children }: { label: string; children: ReactNode }) {
  return (
    <div className="flex items-baseline justify-between gap-4 border-b pb-2">
      <dt className="text-muted-foreground">{label}</dt>
      <dd className="min-w-0 text-right break-all text-foreground">{children}</dd>
    </div>
  );
}

export function DefinitionList({ children, testId }: { children: ReactNode; testId?: string }) {
  return (
    <dl className="grid gap-x-8 gap-y-3 text-control sm:grid-cols-2" data-testid={testId}>
      {children}
    </dl>
  );
}

/** `key=value` tags, same chip as the project list. */
export function LabelChips({ labels }: { labels: Record<string, string> | undefined }) {
  const entries = Object.entries(labels ?? {});
  if (entries.length === 0) return <span className="text-muted-foreground">—</span>;
  return (
    <span className="inline-flex flex-wrap justify-end gap-1">
      {entries.map(([key, value]) => (
        <span
          key={key}
          className="rounded-md bg-surface-2 px-1.5 py-0.5 font-mono text-2xs text-muted-foreground"
        >
          {key}={value}
        </span>
      ))}
    </span>
  );
}
