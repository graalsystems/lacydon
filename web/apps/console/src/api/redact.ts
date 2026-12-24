// SPDX-License-Identifier: Apache-2.0
/**
 * Redaction of the secret values a backend response may carry. Applied on read,
 * BEFORE the TanStack Query cache: a redacted value reaches neither a component, nor the developer
 * tools, nor a capture. The reasons, resource by resource, are in
 * `features/access/access-api.ts` (lot L4).
 */
export const SECRET_KEYS = [
  // `Secret.data`: the value of a secret (unsealed by `GET /secrets/{id}`, sealed in lists).
  'data',
  // `Identity.secret`: the client secret of an agent token (returned to an administrator).
  'secret',
  // `Application.remote_application_secret`: returned only once, at creation (SEC-10, 2026-10-06;
  // before, in clear text on every read). Kept here as a defense.
  'remote_application_secret',
  // `IdentityProvider.client_secret`: stored and returned unsealed (RT-17 review).
  'client_secret',
  // `User.password`: masked by `UserManager`, not by `RoleManager#principalOf`.
  'password',
] as const;

/** Copy without the secret keys. A value that is not an object is returned as is. */
export function redact<T>(value: T): T {
  if (value === null || typeof value !== 'object' || Array.isArray(value)) return value;
  const copy: Record<string, unknown> = { ...(value as Record<string, unknown>) };
  for (const key of SECRET_KEYS) delete copy[key];
  return copy as T;
}

export const redactAll = <T>(values: T[] | undefined | null): T[] => (values ?? []).map(redact);
