// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { FieldSpec } from './field-spec';

/**
 * Étiquettes (`labels` du contrat : objet `clé → valeur`) — UNE seule façon de les saisir dans toute
 * la console : le champ `keyvalue` (une ligne clé / valeur par étiquette, « Ajouter une entrée »).
 * Un écran prend `labelsField` pour le champ, `labelsSchema` pour la validation et `labelsPayload`
 * pour l'objet envoyé ; il n'écrit ni textarea `clé=valeur`, ni règle de clé à lui.
 *
 * Clé : celle d'un label Kubernetes, préfixe facultatif compris (`graal.systems/project`,
 * `domaine`) — lettres, chiffres, `.`, `_`, `-` et `/`, 253 caractères au plus, commençant par une
 * lettre ou un chiffre. Valeur libre, vide comprise.
 */
export const LABEL_KEY = /^[A-Za-z0-9][A-Za-z0-9._/-]{0,252}$/u;

/** Valeur du champ → étiquettes ; `undefined` si ce n'est pas un objet de chaînes à clés valides. */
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

/** Étiquettes à écrire dans la charge utile : `undefined` quand il n'y en a aucune (champ retiré). */
export function labelsPayload(value: unknown): Record<string, string> | undefined {
  const labels = parseLabels(value) ?? {};
  return Object.keys(labels).length > 0 ? labels : undefined;
}

/** Valeur initiale du champ pour une ressource existante. */
export const labelsValue = (labels: Record<string, string> | null | undefined): Record<string, string> => ({
  ...(labels ?? {}),
});

/** Règle des étiquettes ; `invalidLabels` est traduit par `FormFields` (`ERROR_KEYS`). */
export const labelsSchema = z
  .unknown()
  .optional()
  .refine((value) => parseLabels(value) !== undefined, 'invalidLabels');

/** Champ des étiquettes ; libellé « Étiquettes » par défaut, `name` = `labels` par défaut. */
export const labelsField = (t: TFunction, label?: string, name = 'labels'): FieldSpec => ({
  name,
  kind: 'keyvalue',
  label: label ?? t('patterns.form.labels.label'),
  description: t('patterns.form.labels.help'),
  wide: true,
});
