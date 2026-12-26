// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { resourceTypeLabel } from '@/features/references/resource-type-label';

/** `@{kind:name}`, as the archive writes what a definition cites (ADR 0137); `?kind` is an object without a name. */
const REFERENCE = /^@\{(\??)([a-z][a-z-]*):(.*)\}$/su;

/** A reference in words (`Identity: alimentation`); a text of another shape is shown as it is. */
export function referenceWords(t: TFunction, reference: string): string {
  const match = REFERENCE.exec(reference);
  if (!match) return reference;
  const [, unnamed, written = '', name = ''] = match;
  const external = written.startsWith('external-');
  const kind = external ? written.slice('external-'.length) : written;
  // `\` and `}` are escaped in a name (and `/`, inside the path to another project's object).
  const plain = name.replace(/\\([\\}/])/gu, '$1');
  const label = resourceTypeLabel(t, kind);
  if (unnamed) return t('projectDefinitions.reference.unnamed', { kind: label, number: plain });
  const words = t('projectDefinitions.reference.named', { kind: label, name: plain });
  return external ? t('projectDefinitions.reference.external', { reference: words }) : words;
}
