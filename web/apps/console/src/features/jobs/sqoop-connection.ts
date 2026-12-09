// SPDX-License-Identifier: Apache-2.0
/**
 * Sqoop clé en main (ADR 0071, 2026-10-19) : un job `apachesqoop` peut nommer une **connexion de
 * données du projet** (`SqoopOptions.connection_id`). graal-api construit alors `--connect` et
 * `--username` depuis la connexion et remet le mot de passe (son secret) au run : la ligne ne doit
 * porter NI `--connect` NI `--username`, et `password_env` reste vide. Sans connexion, l'ancienne
 * syntaxe tient : `--connect jdbc:…` sur la ligne, le mot de passe par `password_env`.
 *
 * Mêmes règles que `JobManager#checkOptions` (400 `INVALID_DEFINITION` avec connexion, 400
 * `MISSING_PARAMETER` sans connexion ni `--connect`), appliquées avant l'envoi par l'assistant et
 * rejouées par le mock MSW. Ce module n'importe rien : la console comme les mocks le lisent.
 */

/** Les options qu'une connexion fournit à la ligne Sqoop. */
export const SQOOP_CONNECTION_OPTIONS = ['--connect', '--username'] as const;
export type SqoopConnectionOption = (typeof SQOOP_CONNECTION_OPTIONS)[number];

export type SqoopConnectionProblem =
  /** Connexion choisie, et la ligne porte `--connect` ou `--username`. */
  | 'lineHasConnection'
  /** Connexion choisie, et `password_env` est renseigné. */
  | 'passwordEnvWithConnection'
  /** Ni connexion, ni `--connect` sur la ligne. */
  | 'missingConnect';

const text = (value: unknown): string => (typeof value === 'string' ? value.trim() : '');

/**
 * Les options de connexion présentes sur une ligne Sqoop, formes `--opt valeur` et `--opt=valeur`.
 * Le découpage du backend (`SqoopCommand#split`) retire les guillemets d'un mot : on les retire aussi.
 */
export function sqoopConnectionOptionsIn(command: unknown): SqoopConnectionOption[] {
  const words = text(command)
    .split(/\s+/u)
    .map((word) => word.replace(/^["']+|["']+$/gu, ''));
  return SQOOP_CONNECTION_OPTIONS.filter((option) =>
    words.some((word) => word === option || word.startsWith(`${option}=`)),
  );
}

/**
 * Ce qui empêche la création d'un job Sqoop, au vu de sa ligne, de sa connexion et de `password_env`.
 * Une ligne vide n'est pas jugée ici (`command` est requis par ailleurs).
 */
export function sqoopConnectionProblems(options: {
  command?: unknown;
  connection_id?: unknown;
  password_env?: unknown;
}): SqoopConnectionProblem[] {
  if (!text(options.command)) return [];
  const present = sqoopConnectionOptionsIn(options.command);
  if (text(options.connection_id)) {
    return [
      ...(present.length > 0 ? (['lineHasConnection'] as const) : []),
      ...(text(options.password_env) ? (['passwordEnvWithConnection'] as const) : []),
    ];
  }
  return present.includes('--connect') ? [] : ['missingConnect'];
}
