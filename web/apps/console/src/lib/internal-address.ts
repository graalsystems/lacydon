// SPDX-License-Identifier: Apache-2.0

/**
 * An address written from the root of the console that no browser can read as another origin: no scheme,
 * no `//host`, no backslash or control character (both are read as something else), no `.` or `..` segment.
 */
export function isInternalAddress(address: string): boolean {
  if (!address.startsWith('/') || address.startsWith('//')) return false;
  // eslint-disable-next-line no-control-regex -- control characters are what is refused
  if (/[\\\u0000-\u001f\u007f-\u009f]/u.test(address)) return false;
  const path = address.split(/[?#]/u, 1)[0] ?? '';
  return !path.split('/').some((segment) => /^(\.|%2e){1,2}$/iu.test(segment));
}
