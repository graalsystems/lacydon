// SPDX-License-Identifier: Apache-2.0
/**
 * Formatting shared by the screens of the Data area (buckets, catalog, warehouses). No
 * text here: units come out of `Intl.NumberFormat`.
 */

/**
 * Size of an object. The contract declares `BlobMetadata.size` as a **string**, the backend emits a
 * **number** (`Long size`): both are accepted, and an unreadable value renders `—`. Implementation shared
 * with instance types (`@/lib/instance-type-format`).
 */
export { formatBytes } from '@/lib/instance-type-format';

export const formatDate = (value: string | undefined, locale: string): string =>
  value
    ? new Intl.DateTimeFormat(locale, { dateStyle: 'medium', timeStyle: 'short' }).format(new Date(value))
    : '—';
