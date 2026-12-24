// SPDX-License-Identifier: Apache-2.0
/**
 * Turnkey Sqoop (ADR 0071, 2026-10-19): an `apachesqoop` job can name a **data connection of the
 * project** (`SqoopOptions.connection_id`). graal-api then builds `--connect` and
 * `--username` from the connection and hands the password (its secret) to the run: the command line must
 * carry NEITHER `--connect` NOR `--username`, and `password_env` stays empty. Without a connection, the old
 * syntax holds: `--connect jdbc:…` on the line, the password through `password_env`.
 *
 * Same rules as `JobManager#checkOptions` (400 `INVALID_DEFINITION` with a connection, 400
 * `MISSING_PARAMETER` without a connection or `--connect`), applied before sending by the wizard and
 * replayed by the MSW mock. This module imports nothing: the console and the mocks read it.
 */

/** The options a connection provides to the Sqoop command line. */
export const SQOOP_CONNECTION_OPTIONS = ['--connect', '--username'] as const;
export type SqoopConnectionOption = (typeof SQOOP_CONNECTION_OPTIONS)[number];

export type SqoopConnectionProblem =
  /** Connection chosen, and the line carries `--connect` or `--username`. */
  | 'lineHasConnection'
  /** Connection chosen, and `password_env` is filled in. */
  | 'passwordEnvWithConnection'
  /** Neither a connection nor `--connect` on the line. */
  | 'missingConnect';

const text = (value: unknown): string => (typeof value === 'string' ? value.trim() : '');

/**
 * The connection options present on a Sqoop line, forms `--opt value` and `--opt=value`.
 * The backend's splitting (`SqoopCommand#split`) removes the quotes of a word: we remove them too.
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
 * What prevents the creation of a Sqoop job, given its line, its connection and `password_env`.
 * An empty line is not judged here (`command` is required elsewhere).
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
