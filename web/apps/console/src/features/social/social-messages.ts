// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { classifyError, errorDetail, problemDescription } from '@/components/patterns';

/**
 * The message of a refused or failed social action (follow, react, comment): permission refusal
 * (401/403) and vanished activity or subscription (404) said and TRANSLATED, disabled feature (501)
 * "unavailable", busy database "retry in N s"; otherwise the contract's reason. Never the
 * English `message` of a 403 (same rule as `access/delete-messages.ts`).
 */
export type SocialGesture = 'follow' | 'react' | 'comment' | 'editComment' | 'deleteComment';

export function socialFailureMessage(t: TFunction, error: unknown, gesture: SocialGesture): string {
  const kind = classifyError(error);
  if (kind === 'forbidden') return t(`social.errors.forbidden.${gesture}`);
  if (kind === 'not-found') return t(`social.errors.notFound.${gesture}`);
  if (kind === 'unavailable') return t('social.errors.unavailable');
  if (kind === 'busy') return problemDescription(t, kind, error);
  return t('social.errors.failed', { detail: errorDetail(error) ?? t('security.common.unknownDetail') });
}
