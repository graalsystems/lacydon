// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { resourceTypesFr } from '@/i18n/locales/resource-types.fr';

/** `install.sh`, `{id}`: a dot would nest the translation key, braces would interpolate it. */
export const resourceTypeKey = (type: string): string => type.toLowerCase().replace(/[.{}]/gu, '_');

const known = (key: string): key is keyof typeof resourceTypesFr => Object.hasOwn(resourceTypesFr, key);

/** A raw resource type, in words; one nobody has labelled yet stays readable (`public-ip` → `Public ip`). */
export function resourceTypeLabel(t: TFunction, type: string): string {
  const key = resourceTypeKey(type);
  if (known(key)) return t(`resourceTypes.${key}`);
  const words = type.replace(/[-_.{}]+/gu, ' ').trim();
  return words.charAt(0).toUpperCase() + words.slice(1);
}
