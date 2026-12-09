// SPDX-License-Identifier: Apache-2.0
/**
 * Caviardage des valeurs secrètes qu'une réponse du backend peut porter. Appliqué à la lecture,
 * AVANT le cache de TanStack Query : une valeur caviardée n'atteint ni un composant, ni les outils
 * de développement, ni une capture. Les raisons, ressource par ressource, sont dans
 * `features/access/access-api.ts` (lot L4).
 */
export const SECRET_KEYS = [
  // `Secret.data` : la valeur d'un secret (ouverte par `GET /secrets/{id}`, scellée en liste).
  'data',
  // `Identity.secret` : le secret client d'un jeton d'agent (rendu à un administrateur).
  'secret',
  // `Application.remote_application_secret` : rendu une seule fois, à la création (SEC-10, 2026-10-06 ;
  // avant, en clair à chaque lecture). Gardé ici en défense.
  'remote_application_secret',
  // `IdentityProvider.client_secret` : stocké et rendu non scellé (revue RT-17).
  'client_secret',
  // `User.password` : masqué par `UserManager`, pas par `RoleManager#principalOf`.
  'password',
] as const;

/** Copie sans les clés secrètes. Une valeur qui n'est pas un objet est rendue telle quelle. */
export function redact<T>(value: T): T {
  if (value === null || typeof value !== 'object' || Array.isArray(value)) return value;
  const copy: Record<string, unknown> = { ...(value as Record<string, unknown>) };
  for (const key of SECRET_KEYS) delete copy[key];
  return copy as T;
}

export const redactAll = <T>(values: T[] | undefined | null): T[] => (values ?? []).map(redact);
