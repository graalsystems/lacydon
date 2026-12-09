// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { classifyError, errorCode, errorDetail, problemDescription } from '@/components/patterns';

/**
 * Le message d'une suppression refusée ou échouée, partagé par `DeleteAction` et les suppressions
 * en ligne (bibliothèques…) : refus de droit (401/403) dit et traduit, base occupée (503/504)
 * « réessayez dans N s », sinon la raison du contrat. Jamais le `message` anglais d'un 403.
 */
export function deleteFailureMessage(t: TFunction, error: unknown): string {
  // ADR 0121 : un groupe SCIM ne s'écrit que par l'annuaire (409). L'écran masque déjà le geste ; si le 409
  // arrive quand même (groupe passé sous SCIM entre-temps), il est dit en clair, pas en anglais du backend.
  if (errorCode(error) === 'GROUP_MANAGED_BY_SCIM') return t('access.scim.group.managed');
  const kind = classifyError(error);
  if (kind === 'forbidden') return t('access.common.deleteForbidden');
  if (kind === 'busy') return problemDescription(t, kind, error);
  return t('access.common.deleteFailed', {
    detail: errorDetail(error) ?? t('security.common.unknownDetail'),
  });
}
