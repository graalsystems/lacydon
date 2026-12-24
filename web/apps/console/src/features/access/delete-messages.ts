// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { classifyError, errorCode, errorDetail, problemDescription } from '@/components/patterns';

/**
 * The message of a refused or failed deletion, shared by `DeleteAction` and inline
 * deletions (libraries…): permission refusal (401/403) stated and translated, busy database (503/504)
 * "retry in N s", otherwise the contract reason. Never the English `message` of a 403.
 */
export function deleteFailureMessage(t: TFunction, error: unknown): string {
  // ADR 0121: a SCIM group is only written by the directory (409). The screen already hides the gesture; if the 409
  // arrives anyway (group moved under SCIM meanwhile), it is stated plainly, not in backend English.
  if (errorCode(error) === 'GROUP_MANAGED_BY_SCIM') return t('access.scim.group.managed');
  const kind = classifyError(error);
  if (kind === 'forbidden') return t('access.common.deleteForbidden');
  if (kind === 'busy') return problemDescription(t, kind, error);
  return t('access.common.deleteFailed', {
    detail: errorDetail(error) ?? t('security.common.unknownDetail'),
  });
}
