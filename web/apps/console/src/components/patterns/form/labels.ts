// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { FieldSpec } from './field-spec';

/**
 * Tags (contract `labels`: `key → value` object) — ONE single way to enter them in the whole
 * console: the `keyvalue` field (one key / value row per tag, "Add an entry").
 * A screen takes `labelsField` for the field, `labelsSchema` for validation and `labelsPayload`
 * for the object sent; it writes neither a `key=value` textarea nor a key rule of its own.
 *
 * Key: that of a Kubernetes label, optional prefix included (`graal.systems/project`,
 * `domain`) — letters, digits, `.`, `_`, `-` and `/`, 253 characters at most, starting with a
 * letter or a digit. Free value, empty included.
 */
export const LABEL_KEY = /^[A-Za-z0-9][A-Za-z0-9._/-]{0,252}$/u;

/** Field value → tags; `undefined` if it is not an object of strings with valid keys. */
export function parseLabels(value: unknown): Record<string, string> | undefined {
  if (value === undefined || value === null) return {};
  if (typeof value !== 'object' || Array.isArray(value)) return undefined;
  const labels: Record<string, string> = {};
  for (const [key, raw] of Object.entries(value as Record<string, unknown>)) {
    if (!LABEL_KEY.test(key) || typeof raw !== 'string') return undefined;
    labels[key] = raw;
  }
  return labels;
}

/** Tags to write in the payload: `undefined` when there are none (field removed). */
export function labelsPayload(value: unknown): Record<string, string> | undefined {
  const labels = parseLabels(value) ?? {};
  return Object.keys(labels).length > 0 ? labels : undefined;
}

/** Initial value of the field for an existing resource. */
export const labelsValue = (labels: Record<string, string> | null | undefined): Record<string, string> => ({
  ...(labels ?? {}),
});

/** Tag rule; `invalidLabels` is translated by `FormFields` (`ERROR_KEYS`). */
export const labelsSchema = z
  .unknown()
  .optional()
  .refine((value) => parseLabels(value) !== undefined, 'invalidLabels');

/** Tags field; label "Labels" by default, `name` = `labels` by default. */
export const labelsField = (t: TFunction, label?: string, name = 'labels'): FieldSpec => ({
  name,
  kind: 'keyvalue',
  label: label ?? t('patterns.form.labels.label'),
  description: t('patterns.form.labels.help'),
  wide: true,
});
