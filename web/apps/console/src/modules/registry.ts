// SPDX-License-Identifier: Apache-2.0
/**
 * The installed modules, checked and their texts registered once, at start (`main.tsx`). A module
 * that cannot work makes the console refuse to start rather than show half of it.
 */
import i18n, { LANGUAGES } from '@/i18n';
import { installedModules } from '@/modules/installed';
import type { ConsoleModule, ConsolePage, ModuleMessages } from './types';

/** Same as the server's (`ModuleRegistry`). */
const MODULE_ID = /^[a-z][a-z0-9-]{1,62}$/;
const SEGMENTS = /^[a-z0-9-]+(\/[a-z0-9-]+)*$/;

export const moduleNamespace = (moduleId: string): string => `module-${moduleId}`;

function text(messages: ModuleMessages, key: string): boolean {
  const found = key
    .split('.')
    .reduce<string | ModuleMessages | undefined>(
      (node, part) => (typeof node === 'object' ? node[part] : undefined),
      messages,
    );
  return typeof found === 'string';
}

export function checkModules(modules: readonly ConsoleModule[]): void {
  const refuse = (reason: string): never => {
    throw new Error(`Console modules: ${reason}`);
  };
  const ids = new Set<string>();
  for (const module of modules) {
    if (!MODULE_ID.test(module.id)) refuse(`"${module.id}" is not a valid module id`);
    if (ids.has(module.id)) refuse(`the module id "${module.id}" is already taken`);
    ids.add(module.id);
    const unique = (kind: string, values: string[]) => {
      const seen = new Set<string>();
      for (const value of values) {
        if (!SEGMENTS.test(value)) refuse(`${module.id}: "${value}" is not a valid ${kind}`);
        if (seen.has(value)) refuse(`${module.id}: the ${kind} "${value}" is already taken`);
        seen.add(value);
      }
    };
    unique(
      'page path',
      module.pages.map((page) => page.path),
    );
    unique(
      'tab id',
      (module.tableTabs ?? []).map((tab) => tab.id),
    );
    for (const { labelKey } of [...module.pages, ...(module.tableTabs ?? [])])
      for (const language of LANGUAGES)
        if (!text(module.locales[language], labelKey))
          refuse(`${module.id}: no "${language}" text for "${labelKey}"`);
  }
}

checkModules(installedModules);
for (const module of installedModules)
  for (const language of LANGUAGES)
    i18n.addResourceBundle(language, moduleNamespace(module.id), module.locales[language], true, true);

export const modules: readonly ConsoleModule[] = installedModules;

/** The page a URL under `/modules/<module>/` shows: the longest path that leads it. */
export function findPage(
  moduleId: string,
  url: string,
): { module: ConsoleModule; page: ConsolePage; rest: string } | undefined {
  const module = modules.find((candidate) => candidate.id === moduleId);
  const wanted = url.replace(/\/+$/, '');
  const page = module?.pages
    .filter((candidate) => wanted === candidate.path || wanted.startsWith(`${candidate.path}/`))
    .sort((a, b) => b.path.length - a.path.length)[0];
  return module && page ? { module, page, rest: wanted.slice(page.path.length + 1) } : undefined;
}
