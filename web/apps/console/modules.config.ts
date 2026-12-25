// SPDX-License-Identifier: Apache-2.0
/**
 * Console built with add-on modules (ADR 0130, `src/modules/README.md`): `GRAAL_CONSOLE_MODULES`
 * names the file that REPLACES `src/modules/installed.ts`. Read by Vite, Vitest and
 * `scripts/typecheck-modules.mjs`; without it, nothing here changes anything.
 */
import { existsSync, statSync } from 'node:fs';
import { dirname, isAbsolute } from 'node:path';
import { fileURLToPath, URL } from 'node:url';

const SRC = fileURLToPath(new URL('./src', import.meta.url));

/**
 * Packages a module shares with the console: resolved from the console even when the module lives
 * elsewhere. Two Reacts, two routers or two query caches would not see each other.
 */
export const SHARED_PACKAGES = [
  '@graal/api',
  '@graalsystems/react',
  '@tanstack/react-query',
  '@tanstack/react-router',
  'i18next',
  'lucide-react',
  'react',
  'react-dom',
  'react-i18next',
  'sonner',
  'zod',
];

/** What the tests of a module use besides, resolved from the console in the same way. */
export const SHARED_TEST_PACKAGES = ['@testing-library/react', 'msw', 'vitest'];

export function modulesFile(value = process.env['GRAAL_CONSOLE_MODULES']): string | undefined {
  if (!value) return undefined;
  if (!isAbsolute(value)) throw new Error(`GRAAL_CONSOLE_MODULES must be an absolute path, got "${value}"`);
  if (!existsSync(value) || !statSync(value).isFile())
    throw new Error(`GRAAL_CONSOLE_MODULES: no such file "${value}"`);
  return value;
}

export function consoleModules(value?: string) {
  const file = modulesFile(value);
  return {
    directory: file ? dirname(file) : undefined,
    // Order matters: `@/modules/installed` before `@`.
    alias: { ...(file ? { '@/modules/installed': file } : {}), '@': SRC },
    dedupe: file ? [...SHARED_PACKAGES, ...SHARED_TEST_PACKAGES] : [],
  };
}
