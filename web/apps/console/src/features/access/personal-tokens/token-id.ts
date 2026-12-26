// SPDX-License-Identifier: Apache-2.0

/** The beginning of a token id: the same in the person's list and in the audit log, so one leads to the other. */
export const tokenIdStart = (id: string): string => id.slice(0, 8);

const CLIENT = /^personal-token(?::(.+))?$/u;

/**
 * The `azp` of a call made with a personal token: `personal-token:<id>`, or `personal-token` on older lines.
 * `undefined` for any other client.
 */
export function personalTokenClient(azp: string | undefined): { id?: string } | undefined {
  const match = azp ? CLIENT.exec(azp) : null;
  if (!match) return undefined;
  return match[1] ? { id: match[1] } : {};
}
