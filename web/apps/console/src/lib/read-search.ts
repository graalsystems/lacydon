// SPDX-License-Identifier: Apache-2.0
import { parseSearchWith } from '@tanstack/react-router';

/**
 * Reads the query of an address. A number is one only when it is written the way it prints: a version (`1.10`) and an
 * identifier of twenty digits keep every character that was typed.
 */
export const readSearch = parseSearchWith((text) => {
  const value: unknown = JSON.parse(text);
  if (typeof value === 'number' && String(value) !== text) throw new SyntaxError(text);
  return value;
});
