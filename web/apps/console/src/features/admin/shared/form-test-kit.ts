// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';

/**
 * Outils des tests de formulaires du lot L5 (même convention que `access-forms.test.ts`) :
 *   - `t` d'essai : rend la clé, suivie des variables — assez pour vérifier QUEL message part ;
 *   - `issues` : les erreurs d'un `safeParse`, par chemin.
 */
export const t = ((key: string, options?: Record<string, unknown>) =>
  options && Object.keys(options).length > 0
    ? `${key}:${Object.values(options).map(String).join(',')}`
    : key) as unknown as TFunction;

export const issues = (result: {
  success: boolean;
  error?: { issues: { path: PropertyKey[]; message: string }[] };
}) => Object.fromEntries((result.error?.issues ?? []).map((issue) => [issue.path.join('.'), issue.message]));
