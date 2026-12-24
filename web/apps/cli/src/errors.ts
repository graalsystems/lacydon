// SPDX-License-Identifier: Apache-2.0
/**
 * STABLE exit codes of the CLI (documented by `graal --help` and `CLAUDE.md`). A script that
 * chains `graal kinit` can rely on them: they do not change meaning from one version to the next.
 */
export const EXIT = {
  ok: 0,
  /** Unexpected error (bug, unreadable response). */
  error: 1,
  /** Invalid command line. */
  usage: 2,
  /** No session, session expired or token refused (401): `graal login`. */
  login: 3,
  /** graal refuses (400, 403, 404, 409): nothing the CLI can fix on its own. */
  refused: 4,
  /** Feature turned off on the server side (501 `feature_disabled`). */
  disabled: 5,
  /** Kerberos of the workstation absent or not supported (MIT ≥ 1.13 with PKINIT required). */
  kerberos: 6,
  /** `kinit` (or `kdestroy`) failed. */
  kinit: 7,
  /** Network, timeout, server unavailable (5xx other than 501). */
  unavailable: 8,
} as const;

export type ExitCode = (typeof EXIT)[keyof typeof EXIT];

/** An error meant for the user: a short message, an exit code, an optional hint. */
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
