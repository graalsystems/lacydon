// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { CircleSlashIcon, ShieldAlertIcon, TimerIcon, TriangleAlertIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import {
  classifyError,
  errorCode,
  errorDetail,
  problemDescription,
  retryAfterSeconds,
} from '@/components/patterns';
import { cn } from '@/lib/utils';

/**
 * Codes of the `ai` context that deserve a translated text (the backend `message` is a technical
 * English text): budget exhausted (429 with `Retry-After`), agent revoked, approval conflicts.
 */
export const AI_CODES = [
  'llm_quota_exceeded',
  'AGENT_REVOKED',
  'APPROVER_IS_AGENT_OWNER',
  'APPROVER_MUST_BE_HUMAN',
  'APPROVAL_NOT_PENDING',
  'REAUTHENTICATION_REQUIRED',
  'PROVIDER_READ_ONLY',
  'MODEL_READ_ONLY',
  'RAG_DOCUMENT_TOO_LARGE',
  'RAG_DOCUMENT_UNSUPPORTED',
  'RAG_DOCUMENT_UNREADABLE',
  'RAG_DOCUMENT_EMPTY',
  'RAG_DIMENSION_MISMATCH',
  'AGENT_PRINCIPAL_NOT_FOUND',
] as const;
type AiCode = (typeof AI_CODES)[number];

export type AiProblemView = { tone: 'neutral' | 'warning' | 'danger'; title: string; description: string };

export function aiProblem(t: TFunction, error: unknown): AiProblemView {
  const code = AI_CODES.find((known) => known === errorCode(error)) as AiCode | undefined;
  if (code === 'llm_quota_exceeded') {
    const seconds = retryAfterSeconds(error);
    return {
      tone: 'warning',
      title: t('ai.errors.quota.title'),
      description:
        seconds === undefined
          ? t('ai.errors.quota.description')
          : t('ai.errors.quota.retryIn', { count: seconds }),
    };
  }
  const kind = classifyError(error);
  if (code) {
    return {
      tone: kind === 'forbidden' ? 'warning' : 'danger',
      title: t(`patterns.states.${kind}.title`),
      description: t(`ai.errors.codes.${code}`),
    };
  }
  return {
    tone: kind === 'unavailable' ? 'neutral' : kind === 'busy' || kind === 'forbidden' ? 'warning' : 'danger',
    title: t(`patterns.states.${kind}.title`),
    description: problemDescription(t, kind, error),
  };
}

/** The text of a failure toast: title and cause, never the English `message` alone. */
export function aiProblemText(t: TFunction, error: unknown): string {
  const view = aiProblem(t, error);
  return `${view.title} — ${view.description}`;
}

const TONES = {
  neutral: 'border bg-surface-2 text-muted-foreground',
  warning: 'border border-warning/30 bg-warning-subtle text-warning-text',
  danger: 'border border-danger/30 bg-danger-subtle text-danger-text',
} as const;

/**
 * Failure banner of a wizard or an action of the AI area. A switched-off feature (501) is stated in
 * a neutral tone, without `role="alert"` (console rule 2); everything else is an alert.
 */
export function AiProblem({ error, testId }: { error: unknown; testId?: string }) {
  const { t } = useTranslation();
  const view = aiProblem(t, error);
  const Icon =
    view.tone === 'neutral'
      ? CircleSlashIcon
      : errorCode(error) === 'llm_quota_exceeded'
        ? TimerIcon
        : view.tone === 'warning'
          ? ShieldAlertIcon
          : TriangleAlertIcon;
  const detail = view.tone === 'danger' ? errorDetail(error) : undefined;
  return (
    <div
      {...(view.tone === 'neutral' ? {} : { role: 'alert' })}
      className={cn('flex items-start gap-2 rounded-lg px-3 py-2 text-control', TONES[view.tone])}
      data-testid={testId}
      data-tone={view.tone}
      data-code={errorCode(error) ?? ''}
    >
      <Icon className="mt-0.5 size-4 shrink-0" aria-hidden />
      <div className="min-w-0 space-y-0.5">
        <p className="font-medium">{view.title}</p>
        <p className="text-2xs opacity-90">{view.description}</p>
        {detail && detail !== view.description && (
          <p className="font-mono text-2xs break-all opacity-80">{detail}</p>
        )}
      </div>
    </div>
  );
}
