// SPDX-License-Identifier: Apache-2.0
import i18next from 'i18next';

/**
 * Tailles et gabarits des types d'instance, lisibles par un humain — UN seul formateur pour tous les écrans
 * qui montrent un type d'instance (catalogue, détail, infrastructures, formulaires de job, d'espace, d'endpoint,
 * de flux et d'entrepôt géré, « Tarifs »).
 *
 * Pourquoi (2026-10-30, prod) : `InstanceType.memory|storage|gpu_memory` sont des `DataSize` Spring que
 * `DataSizeSerializer` écrit par `DataSize#toString()`, c'est-à-dire EN OCTETS (« 536870912B », « 17179869184B »).
 * La console les affichait tels quels ; le mock, lui, rendait la forme du CSV de graine (« 512MB »), ce qui
 * masquait le défaut. Toutes les formes connues sont lues : octets nus (`536870912`, `536870912B`), unités Spring
 * (`512MB`, `4GB` — multiples de 1 024, comme `DataSize.parse`), unités Kubernetes binaires (`8Gi`, `512Mi`) et
 * décimales (`8G`, `500M`). Une valeur illisible est rendue telle quelle, jamais inventée.
 *
 * Aucun texte à traduire : les unités sortent d'`Intl.NumberFormat` (« 8 Go » en français, « 8 GB » en anglais),
 * comme les tailles de fichier de l'aire Données ; « vCPU » et « GPU » sont des sigles invariants.
 */

const BYTE_UNITS = ['byte', 'kilobyte', 'megabyte', 'gigabyte', 'terabyte', 'petabyte'] as const;
const PREFIXES = ['', 'K', 'M', 'G', 'T', 'P'] as const;
const DATA_SIZE = /^\s*(\d+(?:[.,]\d+)?)\s*([kmgtp]?)(i?)(b?)\s*$/iu;

const currentLocale = (): string => i18next.language || 'fr';

/** Une taille (`DataSize` Spring, quantité Kubernetes ou nombre d'octets) → octets ; illisible → `undefined`. */
export function parseDataSize(value: string | number | null | undefined): number | undefined {
  if (value === null || value === undefined) return undefined;
  if (typeof value === 'number') return Number.isFinite(value) && value >= 0 ? value : undefined;
  const match = DATA_SIZE.exec(value);
  if (!match) return undefined;
  const [, amount = '', prefix = '', binary = '', bytes = ''] = match;
  const power = PREFIXES.indexOf(prefix.toUpperCase() as (typeof PREFIXES)[number]);
  // `Gi`/`GiB` et `GB` (Spring) sont binaires ; `G` seul est la quantité DÉCIMALE de Kubernetes.
  const base = binary || bytes ? 1024 : 1000;
  return Number(amount.replace(',', '.')) * base ** power;
}

/** Octets → « 512 Mo », « 16 Go », « 1,5 To » (unité la plus grande qui laisse au moins 1). */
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

/** Une taille telle que le serveur la rend → lisible ; absente → `—` ; illisible → telle quelle. */
export function formatDataSize(
  value: string | number | null | undefined,
  locale: string = currentLocale(),
): string {
  if (value === null || value === undefined || value === '') return '—';
  const bytes = parseDataSize(value);
  return bytes === undefined ? String(value) : formatBytes(bytes, locale);
}

/** Les champs d'un type d'instance qui en disent le gabarit (`InstanceType` du contrat). */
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
 * GPU : nombre, et mémoire de CHAQUE carte quand le catalogue la donne (« 1 GPU · 16 Go »). Le contrat ne porte
 * pas le modèle de la carte : rien n'est inventé. Sans GPU → `undefined`.
 */
export function formatGpus(
  type: InstanceTypeSize | undefined,
  locale: string = currentLocale(),
): string | undefined {
  if (!type?.gpus) return undefined;
  const count = `${new Intl.NumberFormat(locale).format(type.gpus)} GPU`;
  return type.gpu_memory ? `${count} · ${formatDataSize(type.gpu_memory, locale)}` : count;
}

/** « 2 vCPU · 8 Go », GPU compris : le gabarit d'un type, sans son nom. */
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

/** Libellé d'option d'un sélecteur : « Standard_General_G1_v1 — 2 vCPU · 8 Go » ; type inconnu → son identifiant. */
export function instanceTypeOptionLabel(
  type: InstanceTypeSize | undefined,
  id: string,
  locale: string = currentLocale(),
): string {
  const resources = instanceTypeResources(type, locale);
  return resources ? `${id} — ${resources}` : id;
}
