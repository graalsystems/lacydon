// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import type { FieldSpec, FormValues } from '@/components/patterns';

/**
 * Common building blocks of the lot L5 forms (same conventions as the Access area): generic
 * messages are keys of `patterns.form.errors` (`required`, `invalid`, `tooLong`), the
 * messages specific to a field arrive already translated.
 */
export const NAME_MAX = 128;
export const DESCRIPTION_MAX = 2_000;

export const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');
export const nonEmpty = (value: unknown): value is string => text(value) !== '';

export const requiredText = (max = NAME_MAX) =>
  z.custom<string>(nonEmpty, 'required').refine((value) => text(value).length <= max, 'tooLong');

export const optionalText = (max = DESCRIPTION_MAX) =>
  z
    .unknown()
    .optional()
    .refine((value) => text(value).length <= max, 'tooLong');

/** A mandatory choice among a known list. */
export const oneOf = (choices: readonly string[]) =>
  z.custom<string>((value) => typeof value === 'string' && choices.includes(value), 'required');

/** `description` in the body only if it is not empty. */
export const withText = (values: FormValues, key: string, as = key) => {
  const value = text(values[key]);
  return value ? { [as]: value } : {};
};

/**
 * COMPLETE edited object (`toJsonPatch` compares with the original): unedited keys stay, an emptied
 * field is removed — never set to `''`.
 */
export function edited(entry: Record<string, unknown>, values: FormValues, keys: readonly string[]) {
  const next: Record<string, unknown> = { ...entry };
  for (const key of keys) {
    const value = text(values[key]);
    if (value) next[key] = value;
    else delete next[key];
  }
  return next;
}

/** "description" field, label already translated. */
export const descriptionField = (label: string): FieldSpec => ({
  name: 'description',
  kind: 'textarea',
  label,
  rows: 2,
  wide: true,
});

/** ISO 3166-1 alpha-2 country code (`FR`), as the contract returns it. */
export const COUNTRY = /^[A-Z]{2}$/u;

/** Short name of an execution resource: lowercase, digits and hyphens (it ends up in a k8s name). */
export const RESOURCE_NAME = /^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$/u;
