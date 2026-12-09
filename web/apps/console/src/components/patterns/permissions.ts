// SPDX-License-Identifier: Apache-2.0
/**
 * Droits effectifs de l'utilisateur courant sur une ressource.
 *
 * Le contrat expose deux opérations (tag `permission`) :
 *   - `findPermissions`  GET /permissions?resource_type&resource_id&principal_type&principal_id → string[]
 *   - `hasPermission`    GET /permissions?metadata&resource_type&resource_id&permission        → boolean
 * On utilise **la première** : une seule requête par ressource, mise en cache par TanStack Query,
 * puis toutes les actions de l'écran se décident en mémoire. `hasPermission` obligerait à une
 * requête par bouton (le legacy le faisait, via la directive `*hasPermission`).
 *
 * Politique, dans l'ordre — elle est ce qui garantit « aucune action cliquable qui finira en 403 » :
 *   1. aucune permission demandée → autorisé (rien à vérifier) ;
 *   2. hors `PermissionsProvider` → REFUSÉ (on échoue fermé, jamais ouvert) ;
 *   3. vérification en cours → `pending` : `Can` masque ou désactive, jamais cliquable ;
 *   4. 501 `feature_disabled` sur /permissions → AUTORISÉ et `unenforced: true` : le backend
 *      n'applique aucun RBAC, il ne renverra donc jamais 403. Griser toute la console dans ce cas
 *      serait faux ;
 *   5. toute autre erreur → refusé (`failed: true`).
 */
import { useQuery } from '@tanstack/react-query';
import { createContext, useContext } from 'react';
import { permissionsQuery } from '@/api/queries';
import { isFeatureDisabled } from './errors';

/** Ressource du modèle RBAC legacy : `{ type: 'job', id: jobId }`, `{ type: 'project', id }`… */
export type ResourceRef = { type: string; id: string };

export type PermissionVerdict = {
  allowed: boolean;
  /** La réponse n'est pas encore connue : l'action doit rester non cliquable. */
  pending: boolean;
  /** Le backend n'applique pas de RBAC (501 `feature_disabled`) : on n'entrave pas l'écran. */
  unenforced: boolean;
  /** La vérification a échoué : refus par défaut. */
  failed: boolean;
};

export type PermissionsContextValue = {
  tenantId: string;
  principalType: string;
  principalId: string | undefined;
  pending: boolean;
  failed: boolean;
};

export const PermissionsContext = createContext<PermissionsContextValue | null>(null);

const ALLOWED: PermissionVerdict = { allowed: true, pending: false, unenforced: false, failed: false };
const DENIED: PermissionVerdict = { allowed: false, pending: false, unenforced: false, failed: true };
const PENDING: PermissionVerdict = { allowed: false, pending: true, unenforced: false, failed: false };
const UNENFORCED: PermissionVerdict = { allowed: true, pending: false, unenforced: true, failed: false };

/**
 * Verdict pour UNE permission sur UNE ressource. `permission` absent = rien à vérifier.
 * Le hook est toujours appelé (React n'accepte pas d'appel conditionnel) : c'est `enabled` qui
 * décide s'il y a une requête.
 */
export function usePermission(
  permission: string | undefined,
  resource: ResourceRef | undefined,
): PermissionVerdict {
  const context = useContext(PermissionsContext);
  const enabled = Boolean(permission && resource && context?.principalId);
  const query = useQuery({
    ...permissionsQuery(
      context?.tenantId ?? '',
      resource?.type ?? '',
      resource?.id ?? '',
      context?.principalType ?? 'user',
      context?.principalId ?? '',
    ),
    enabled,
    retry: false,
    staleTime: 60_000,
  });

  if (!permission || !resource) return ALLOWED;
  if (!context) return DENIED;
  if (context.failed) return DENIED;
  if (context.pending || !context.principalId) return PENDING;
  if (query.isError) return isFeatureDisabled(query.error) ? UNENFORCED : DENIED;
  if (query.isPending) return PENDING;

  const allowed = matchesPermission(query.data ?? [], permission);
  return { allowed, pending: false, unenforced: false, failed: false };
}

/**
 * Le backend rend des **motifs**, pas des chaînes exactes. Mesuré le 2026-09-25 sur graal-api :
 * `Tenant Administrator` → `["/*"]`, `Project Owner` sur un projet → `["/*","/job/*","/project/*"]`.
 * Sans cette règle, un utilisateur qui a tous les droits verrait chaque action grisée. Même
 * sémantique que le legacy (`RoleManager`) : égalité, `*`, ou préfixe quand le motif finit par `/*`.
 */
export function matchesPermission(granted: readonly string[], permission: string): boolean {
  return granted.some(
    (pattern) =>
      pattern === '*' ||
      pattern === permission ||
      (pattern.endsWith('/*') && permission.startsWith(pattern.slice(0, -1))),
  );
}

/** Raccourci booléen, pour un `disabled={…}` hors JSX conditionnel. */
export function useCan(permission: string | undefined, resource: ResourceRef | undefined): boolean {
  return usePermission(permission, resource).allowed;
}
