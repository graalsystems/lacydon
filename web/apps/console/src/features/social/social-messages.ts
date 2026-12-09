// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { classifyError, errorDetail, problemDescription } from '@/components/patterns';

/**
 * Le message d'un geste social refusé ou échoué (suivre, réagir, commenter) : refus de droit
 * (401/403) et activité ou abonnement disparus (404) dits et TRADUITS, fonction coupée (501)
 * « indisponible », base occupée « réessayez dans N s » ; sinon la raison du contrat. Jamais le
 * `message` anglais d'un 403 (même règle que `access/delete-messages.ts`).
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
