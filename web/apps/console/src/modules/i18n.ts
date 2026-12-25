// SPDX-License-Identifier: Apache-2.0
import { useTranslation } from 'react-i18next';
import { moduleNamespace } from './registry';

export type ModuleT = (key: string, options?: Record<string, unknown>) => string;

/**
 * The texts of the installed modules. The `t()` of the core only knows the keys of the core; this one
 * takes any key of the module it is asked for. It follows the language of the console.
 */
export function useModuleTexts(): (moduleId: string) => ModuleT {
  const { i18n } = useTranslation();
  const t = i18n.t as unknown as (this: typeof i18n, key: string, options: object) => string;
  return (moduleId) => (key, options) => t.call(i18n, key, { ...options, ns: moduleNamespace(moduleId) });
}

/** The texts of ONE module, for its own components. */
export function useModuleTranslation(moduleId: string): ModuleT {
  return useModuleTexts()(moduleId);
}
