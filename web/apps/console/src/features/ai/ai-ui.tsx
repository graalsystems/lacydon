// SPDX-License-Identifier: Apache-2.0
import type { JsonPatchOperation } from '@graal/api';
import { EyeOffIcon } from 'lucide-react';
import { useRef } from 'react';
import { useTranslation } from 'react-i18next';
import type { FormValues } from '@/components/patterns';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select';
import { formatDate } from '@/features/data/format';
import { formatNumber, formatRelative } from '@/lib/format';
import { partialFromPatch } from './ai-forms';

/** Display building blocks shared by the screens of the AI area (no hard-coded text). */

/** Absolute date, and relative below; `—` without a value. */
export function When({ value, now }: { value: string | null | undefined; now?: Date }) {
  const { i18n } = useTranslation();
  if (!value) return <span className="text-muted-foreground">—</span>;
  return (
    <span className="inline-flex flex-col">
      <span className="text-foreground">{formatDate(value, i18n.language)}</span>
      <span className="text-2xs text-muted-foreground">
        {formatRelative(new Date(value), now ?? new Date(), i18n.language)}
      </span>
    </span>
  );
}

/** Number in the language's format (tokens, calls). */
export function Count({ value }: { value: number | null | undefined }) {
  const { i18n } = useTranslation();
  return (
    <span className="font-mono tabular-nums">
      {value === undefined || value === null ? '—' : formatNumber(value, i18n.language)}
    </span>
  );
}

/** Technical identifier (clientId, path, operationId). */
export const Mono = ({ children }: { children: React.ReactNode }) => (
  <span className="font-mono text-xs break-all">{children}</span>
);

/**
 * The gateway's "personal data masked" notice: before sending to the model, recognized
 * personal data (emails, phone numbers, IBANs…) is replaced when the project's budget
 * enables it; the log never keeps the content of an exchange.
 */
export function PiiNotice() {
  const { t } = useTranslation();
  return (
    <span
      className="inline-flex items-center gap-1.5 rounded-full border px-2 py-0.5 text-2xs text-muted-foreground"
      data-testid="llm-pii-notice"
    >
      <EyeOffIcon className="size-3" aria-hidden />
      {t('ai.llm.pii.badge')}
    </span>
  );
}

/** SERVER filter (`serverFilters` slot of `ResourceListPage`): a choice from a list. */
export function FilterSelect({
  label,
  value,
  options,
  onChange,
  testId,
}: {
  label: string;
  value: string;
  options: { value: string; label: string }[];
  onChange: (value: string) => void;
  testId: string;
}) {
  return (
    <Select value={value} onValueChange={onChange}>
      <SelectTrigger className="h-7 w-48 text-xs" aria-label={label} data-testid={testId}>
        <SelectValue />
      </SelectTrigger>
      <SelectContent>
        {options.map((option) => (
          <SelectItem key={option.value} value={option.value}>
            {option.label}
          </SelectItem>
        ))}
      </SelectContent>
    </Select>
  );
}

/**
 * `ResourceForm mode="edit"` produces a JSON Patch; the contract of the `ai` context only has partial
 * `PUT`s. This hook keeps the object built by `toPayload` and sends to `save` the ONLY first-level
 * keys touched (`partialFromPatch`). Without a change, `ResourceForm` calls nothing.
 */
export function usePartialEdit<T>(
  build: (values: FormValues) => Record<string, unknown>,
  save: (partial: Record<string, unknown>) => Promise<T>,
) {
  const last = useRef<Record<string, unknown>>({});
  return {
    toPayload: (values: FormValues) => {
      last.current = build(values);
      return last.current;
    },
    onPatch: (operations: JsonPatchOperation[]) => save(partialFromPatch(operations, last.current)),
  };
}
