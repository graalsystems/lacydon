// SPDX-License-Identifier: Apache-2.0
/**
 * Formatages partagés par les écrans de l'aire Données (buckets, catalogue, entrepôts). Aucun
 * texte ici : les unités sortent d'`Intl.NumberFormat`.
 */

/**
 * Taille d'un objet. Le contrat déclare `BlobMetadata.size` en **chaîne**, le backend émet un
 * **nombre** (`Long size`) : les deux sont acceptés, et une valeur illisible rend `—`. Implémentation partagée
 * avec les types d'instance (`@/lib/instance-type-format`).
 */
export { formatBytes } from '@/lib/instance-type-format';

export const formatDate = (value: string | undefined, locale: string): string =>
  value
    ? new Intl.DateTimeFormat(locale, { dateStyle: 'medium', timeStyle: 'short' }).format(new Date(value))
    : '—';
