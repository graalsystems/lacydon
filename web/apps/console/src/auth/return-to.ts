// SPDX-License-Identifier: Apache-2.0
import { isInternalAddress } from '@/lib/internal-address';
import { CALLBACK_PATH, LOGIN_PATH, SILENT_CALLBACK_PATH } from './oidc';

/** The steps of the sign-in itself: coming back to one of them would loop. */
const SIGN_IN_PAGES = [LOGIN_PATH, CALLBACK_PATH, SILENT_CALLBACK_PATH];

/**
 * The address to come back to after signing in (path, query and hash, as they are), or `undefined` if the
 * console must not follow it. `returnTo` can be typed by anyone after `/login`.
 */
export function returnAddress(value: unknown): string | undefined {
  if (typeof value !== 'string' || !isInternalAddress(value)) return undefined;
  // The router ignores case, a trailing slash and the encoding of a letter.
  const path = (value.split(/[?#]/u, 1)[0] ?? '')
    .replace(/%([0-9a-f]{2})/giu, (_, hex: string) => String.fromCharCode(Number.parseInt(hex, 16)))
    .replace(/\/+$/u, '')
    .toLowerCase();
  return SIGN_IN_PAGES.includes(path) ? undefined : value;
}
