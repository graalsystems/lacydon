// SPDX-License-Identifier: Apache-2.0
/**
 * Codes de sortie STABLES de la CLI (documentés par `graal --help` et `CLAUDE.md`). Un script qui
 * enchaîne `graal kinit` peut s'y fier : ils ne changent pas de sens d'une version à l'autre.
 */
export const EXIT = {
  ok: 0,
  /** Erreur inattendue (bogue, réponse illisible). */
  error: 1,
  /** Ligne de commande invalide. */
  usage: 2,
  /** Pas de session, session expirée ou jeton refusé (401) : `graal login`. */
  login: 3,
  /** graal refuse (400, 403, 404, 409) : rien que la CLI puisse corriger seule. */
  refused: 4,
  /** Fonction coupée côté serveur (501 `feature_disabled`). */
  disabled: 5,
  /** Kerberos du poste absent ou non pris en charge (MIT ≥ 1.13 avec PKINIT exigé). */
  kerberos: 6,
  /** `kinit` (ou `kdestroy`) a échoué. */
  kinit: 7,
  /** Réseau, délai dépassé, serveur indisponible (5xx hors 501). */
  unavailable: 8,
} as const;

export type ExitCode = (typeof EXIT)[keyof typeof EXIT];

/** Une erreur destinée à l'utilisateur : un message court, un code de sortie, un indice facultatif. */
export class CliError extends Error {
  readonly exitCode: ExitCode;
  readonly hint: string | undefined;

  constructor(exitCode: ExitCode, message: string, hint?: string) {
    super(message);
    this.name = 'CliError';
    this.exitCode = exitCode;
    this.hint = hint;
  }
}
