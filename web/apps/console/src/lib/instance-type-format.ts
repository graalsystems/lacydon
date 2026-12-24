// SPDX-License-Identifier: Apache-2.0
import i18next from 'i18next';

/**
 * Sizes and shapes of instance types, human-readable — ONE single formatter for all the screens
 * that show an instance type (catalog, detail, infrastructures, job, workspace, endpoint,
 * stream and managed warehouse forms, "Pricing").
 *
 * Why (2026-10-30, production): `InstanceType.memory|storage|gpu_memory` are Spring `DataSize`s that
 * `DataSizeSerializer` writes through `DataSize#toString()`, that is, IN BYTES ("536870912B", "17179869184B").
 * The console showed them as is; the mock, for its part, returned the form of the seed CSV ("512MB"), which
 * hid the defect. All known forms are read: bare bytes (`536870912`, `536870912B`), Spring units
 * (`512MB`, `4GB` — multiples of 1,024, like `DataSize.parse`), binary Kubernetes units (`8Gi`, `512Mi`) and
 * decimal ones (`8G`, `500M`). An unreadable value is returned as is, never made up.
 *
 * No text to translate: the units come out of `Intl.NumberFormat` ("8 Go" in French, "8 GB" in English),
 * like the file sizes of the Data area; "vCPU" and "GPU" are invariant acronyms.
 */

const BYTE_UNITS = ['byte', 'kilobyte', 'megabyte', 'gigabyte', 'terabyte', 'petabyte'] as const;
const PREFIXES = ['', 'K', 'M', 'G', 'T', 'P'] as const;
const DATA_SIZE = /^\s*(\d+(?:[.,]\d+)?)\s*([kmgtp]?)(i?)(b?)\s*$/iu;

const currentLocale = (): string => i18next.language || 'en';

/** A size (Spring `DataSize`, Kubernetes quantity or number of bytes) → bytes; unreadable → `undefined`. */
export function parseDataSize(value: string | number | null | undefined): number | undefined {
  if (value === null || value === undefined) return undefined;
  if (typeof value === 'number') return Number.isFinite(value) && value >= 0 ? value : undefined;
  const match = DATA_SIZE.exec(value);
  if (!match) return undefined;
  const [, amount = '', prefix = '', binary = '', bytes = ''] = match;
  const power = PREFIXES.indexOf(prefix.toUpperCase() as (typeof PREFIXES)[number]);
  // `Gi`/`GiB` and `GB` (Spring) are binary; `G` alone is the DECIMAL Kubernetes quantity.
  const base = binary || bytes ? 1024 : 1000;
  return Number(amount.replace(',', '.')) * base ** power;
}

/** Bytes → "512 MB", "16 GB", "1.5 TB" (largest unit that leaves at least 1). */
export function formatBytes(
  size: number | string | null | undefined,
  locale: string = currentLocale(),
): string {
  const value = typeof size === 'string' ? Number(size) : size;
  if (value === null || value === undefined || !Number.isFinite(value) || value < 0) return '—';
  let amount = value;
  let unit = 0;
  while (amount >= 1024 && unit < BYTE_UNITS.length - 1) {
    amount /= 1024;
    unit += 1;
  }
  return new Intl.NumberFormat(locale, {
    style: 'unit',
    unit: BYTE_UNITS[unit],
    unitDisplay: 'short',
    maximumFractionDigits: unit === 0 ? 0 : 1,
  }).format(amount);
}

/** A size as the server returns it → readable; absent → `—`; unreadable → as is. */
export function formatDataSize(
  value: string | number | null | undefined,
  locale: string = currentLocale(),
): string {
  if (value === null || value === undefined || value === '') return '—';
  const bytes = parseDataSize(value);
  return bytes === undefined ? String(value) : formatBytes(bytes, locale);
}

/** The fields of an instance type that give its shape (contract `InstanceType`). */
export type InstanceTypeSize = {
  id?: string;
  cpus?: number;
  memory?: string;
  storage?: string;
  gpus?: number;
  gpu_memory?: string;
};

export const formatCpus = (cpus: number, locale: string = currentLocale()): string =>
  `${new Intl.NumberFormat(locale, { maximumFractionDigits: 2 }).format(cpus)} vCPU`;

/**
 * GPU: number, and memory of EACH card when the catalog gives it ("1 GPU · 16 GB"). The contract does not carry
 * the card model: nothing is made up. Without GPU → `undefined`.
 */
export function formatGpus(
  type: InstanceTypeSize | undefined,
  locale: string = currentLocale(),
): string | undefined {
  if (!type?.gpus) return undefined;
  const count = `${new Intl.NumberFormat(locale).format(type.gpus)} GPU`;
  return type.gpu_memory ? `${count} · ${formatDataSize(type.gpu_memory, locale)}` : count;
}

/** "2 vCPU · 8 GB", GPU included: the shape of a type, without its name. */
export function instanceTypeResources(
  type: InstanceTypeSize | undefined,
  locale: string = currentLocale(),
): string {
  if (!type) return '';
  return [
    type.cpus !== undefined && type.cpus !== null ? formatCpus(type.cpus, locale) : undefined,
    type.memory ? formatDataSize(type.memory, locale) : undefined,
    formatGpus(type, locale),
  ]
    .filter(Boolean)
    .join(' · ');
}

/** Option label of a selector: "Standard_General_G1_v1 — 2 vCPU · 8 GB"; unknown type → its id. */
export function instanceTypeOptionLabel(
  type: InstanceTypeSize | undefined,
  id: string,
  locale: string = currentLocale(),
): string {
  const resources = instanceTypeResources(type, locale);
  return resources ? `${id} — ${resources}` : id;
}
