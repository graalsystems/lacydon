// SPDX-License-Identifier: Apache-2.0
import type { ContractInstanceTypeFull } from '@/features/admin/infrastructures/infrastructure-api';
import { formatDataSize } from '@/lib/instance-type-format';
import type { ContractEstimation, ContractPrice } from './pricing-api';

/**
 * Calculs purs de la page « Tarifs » (ADR 0089), testés par `pricing-model.test.ts`.
 *
 * La règle est celle de la facture, et une seule :
 *   - `s_billing.price` stocke le prix MENSUEL d'un type d'instance ;
 *   - le prix d'une minute = mensuel ÷ 43 200 (`Constants.MINUTES_IN_MONTH` du backend : 30 × 24 × 60) ;
 *   - une charge (run, espace, endpoint) est comptée en minutes ENTAMÉES, du démarrage effectif à la fin
 *     (`RunUsage.billedMinutes`, `EventManager.computeUsageForDuration` : ⌈secondes ÷ 60⌉), multipliées par son
 *     nombre d'instances (`Usage.quantity = minutes × instances`) ;
 *   - le coût = prix minute × quantité (`CostManager.computeCostFromUsage`, `InvoiceManager.items`, qui arrondit
 *     ensuite chaque ligne de facture au centime).
 *
 * Le TOTAL affiché vient du backend (`POST /estimations`, même calcul que `CostManager`) ; la formule d'ici sert à
 * afficher la grille et à vérifier que l'estimation reçue correspond bien à la grille affichée.
 *
 * Les montants sont calculés en DÉCIMAL EXACT (entiers `bigint`), jamais en flottant : 69,12 ÷ 43 200 vaut 0,0016,
 * pas 0,0016000000000000003.
 */

/** `graal.systems.billing.Constants.MINUTES_IN_MONTH` (30 × 24 × 60). */
export const MINUTES_IN_MONTH = 43_200;
/** Arrondi d'affichage d'un prix à la minute. */
export const PRICE_DIGITS = 4;
/** Une heure, un jour : les raccourcis de durée de la calculatrice. */
export const MINUTES_PER_HOUR = 60;
export const MINUTES_PER_DAY = 1_440;

// --- décimal exact ----------------------------------------------------------------------------

/** Un nombre rationnel `n / d` (d > 0). */
export type Ratio = { n: bigint; d: bigint };

const TEN = 10n;
const pow10 = (exponent: number): bigint => TEN ** BigInt(exponent);

/**
 * Lit un montant du backend : `BigDecimal` sérialisé en nombre JSON (`JavaxMoneyModule`), ou en chaîne (le contrat
 * déclare `amount: string`). Notation exponentielle acceptée (`2E-4`). `null` si ce n'est pas un décimal.
 */
export function parseDecimal(value: unknown): Ratio | null {
  if (typeof value !== 'string' && typeof value !== 'number') return null;
  if (typeof value === 'number' && !Number.isFinite(value)) return null;
  const text = String(value).trim();
  const match = /^([+-])?(\d*)(?:\.(\d*))?(?:[eE]([+-]?\d+))?$/u.exec(text);
  if (!match || (!match[2] && !match[3])) return null;
  const [, sign, whole = '', fraction = '', exponentText] = match;
  const exponent = exponentText ? Number(exponentText) : 0;
  let n = BigInt(`${whole || '0'}${fraction}`);
  let d = pow10(fraction.length);
  if (exponent > 0) n *= pow10(exponent);
  if (exponent < 0) d *= pow10(-exponent);
  if (sign === '-') n = -n;
  return { n, d };
}

const ratio = (n: bigint, d: bigint = 1n): Ratio => ({ n, d });
export const mul = (a: Ratio, b: Ratio): Ratio => ratio(a.n * b.n, a.d * b.d);
export const add = (a: Ratio, b: Ratio): Ratio => ratio(a.n * b.d + b.n * a.d, a.d * b.d);
export const ZERO: Ratio = ratio(0n);

/** Arrondi au plus proche, moitié vers l'extérieur (`RoundingMode.HALF_UP` de la facture), à `digits` décimales. */
export function roundRatio(value: Ratio, digits: number): Ratio {
  const scale = pow10(digits);
  const negative = value.n < 0n !== value.d < 0n;
  const n = value.n < 0n ? -value.n : value.n;
  const d = value.d < 0n ? -value.d : value.d;
  const scaled = n * scale;
  let units = scaled / d;
  if ((scaled % d) * 2n >= d) units += 1n;
  return ratio(negative ? -units : units, scale);
}

/** Égalité exacte de deux rationnels. */
export const sameRatio = (a: Ratio, b: Ratio): boolean => a.n * b.d === b.n * a.d;

/** Un rationnel ARRONDI (≤ 15 chiffres significatifs) en `number`, pour `Intl.NumberFormat`. */
export function toNumber(value: Ratio, digits = 6): number {
  const rounded = roundRatio(value, digits);
  return Number(rounded.n) / Number(rounded.d);
}

// --- grille -----------------------------------------------------------------------------------

/** Le prix d'UNE minute d'instance : mensuel ÷ 43 200. */
export const perMinute = (monthly: Ratio): Ratio => mul(monthly, ratio(1n, BigInt(MINUTES_IN_MONTH)));

/** Le prix d'une heure : 60 minutes. */
export const perHour = (monthly: Ratio): Ratio => mul(perMinute(monthly), ratio(BigInt(MINUTES_PER_HOUR)));

export type PricingRow = {
  /** Le type d'instance (`product_reference`), clé de l'usage et de la grille. */
  reference: string;
  family: string | null;
  cpus: number | null;
  memory: string | null;
  gpus: number | null;
  gpuMemory: string | null;
  /** Absent du catalogue des types d'instance : taille inconnue (le prix reste vrai). */
  unsized: boolean;
  monthly: Ratio;
  currency: string;
  perMinute: Ratio;
  perHour: Ratio;
};

export type OtherPrice = { type: string; reference: string; amount: Ratio; currency: string };

const isInstance = (price: ContractPrice) => (price.product_type ?? '').toUpperCase() === 'INSTANCE';

const FAMILY_ORDER = [
  'development',
  'general',
  'compute-optimized',
  'compute',
  'memory-optimized',
  'memory',
  'gpu',
];
const familyRank = (family: string | null) => {
  const index = family ? FAMILY_ORDER.indexOf(family) : -1;
  return index === -1 ? FAMILY_ORDER.length : index;
};

/**
 * La grille affichée : les prix `INSTANCE`, chacun avec la taille de son type (`GET /instance-types`). Un prix sans
 * montant lisible est écarté (jamais un 0 inventé). Ordre : famille, puis vCPU, puis nom.
 */
export function pricingRows(
  prices: ContractPrice[] | undefined,
  instanceTypes: ContractInstanceTypeFull[] | undefined,
): PricingRow[] {
  const sizes = new Map((instanceTypes ?? []).map((type) => [type.id ?? '', type]));
  const rows: PricingRow[] = [];
  for (const price of prices ?? []) {
    if (!isInstance(price) || !price.product_reference) continue;
    const monthly = parseDecimal(price.amount?.amount);
    if (!monthly) continue;
    const size = sizes.get(price.product_reference);
    rows.push({
      reference: price.product_reference,
      family: size?.family ?? null,
      cpus: typeof size?.cpus === 'number' ? size.cpus : null,
      memory: size?.memory ?? null,
      gpus: typeof size?.gpus === 'number' ? size.gpus : null,
      gpuMemory: size?.gpu_memory ?? null,
      unsized: !size,
      monthly,
      currency: price.amount?.currency ?? 'EUR',
      perMinute: perMinute(monthly),
      perHour: perHour(monthly),
    });
  }
  return rows.sort(
    (a, b) =>
      familyRank(a.family) - familyRank(b.family) ||
      (a.cpus ?? Number.MAX_SAFE_INTEGER) - (b.cpus ?? Number.MAX_SAFE_INTEGER) ||
      a.reference.localeCompare(b.reference),
  );
}

/** Les prix qui ne sont pas des instances (trafic sortant, journaux, support) : leur unité n'est pas la minute. */
export function otherPrices(prices: ContractPrice[] | undefined): OtherPrice[] {
  return (prices ?? [])
    .filter((price) => !isInstance(price) && price.product_reference)
    .flatMap((price) => {
      const amount = parseDecimal(price.amount?.amount);
      return amount
        ? [
            {
              type: (price.product_type ?? '').toUpperCase(),
              reference: price.product_reference ?? '',
              amount,
              currency: price.amount?.currency ?? 'EUR',
            },
          ]
        : [];
    })
    .sort((a, b) => a.type.localeCompare(b.type) || a.reference.localeCompare(b.reference));
}

// --- calculatrice -----------------------------------------------------------------------------

export type ChargeLine = {
  id: string;
  /** Type d'instance choisi ; vide = ligne incomplète. */
  reference: string;
  instances: number;
  minutes: number;
};

/** Une durée saisie en minutes : entière, minute ENTAMÉE comptée (2,1 min → 3), jamais négative. */
export function billedMinutes(minutes: number): number {
  if (!Number.isFinite(minutes) || minutes <= 0) return 0;
  return Math.ceil(minutes - 1e-9);
}

/** Un nombre d'instances : entier ≥ 0. */
export function instancesOf(instances: number): number {
  if (!Number.isFinite(instances) || instances <= 0) return 0;
  return Math.floor(instances);
}

/** La quantité facturée d'une charge : minutes entamées × instances (`Usage.quantity`). */
export const quantityOf = (line: ChargeLine): number =>
  billedMinutes(line.minutes) * instancesOf(line.instances);

/** Une ligne qui coûte quelque chose : type tarifé, au moins une minute et une instance. */
export const isComplete = (line: ChargeLine, priced: ReadonlySet<string>): boolean =>
  priced.has(line.reference) && quantityOf(line) > 0;

/** Le coût d'une charge par la formule de la facture : mensuel × quantité ÷ 43 200. */
export function chargeCost(monthly: Ratio, line: ChargeLine): Ratio {
  return mul(perMinute(monthly), ratio(BigInt(quantityOf(line))));
}

/** Le coût d'UNE minute de la charge (toutes ses instances). */
export function chargePerMinute(monthly: Ratio, line: ChargeLine): Ratio {
  return mul(perMinute(monthly), ratio(BigInt(instancesOf(line.instances))));
}

/** La demande d'estimation (`POST /estimations`) : une requête par charge complète, dans l'ordre des lignes. */
export function toEstimationRequest(lines: ChargeLine[], priced: ReadonlySet<string>): ContractEstimation {
  return {
    requests: lines
      .filter((line) => isComplete(line, priced))
      .map((line) => ({
        name: line.id,
        product_type: 'INSTANCE',
        product_reference: line.reference,
        quantity: quantityOf(line),
      })),
  };
}

export type EstimationView = {
  /** Montant de chaque charge, par identifiant de ligne (`Request.name`), tel que le backend l'a calculé. */
  byLine: Map<string, Ratio>;
  total: Ratio;
  currency: string;
  /**
   * L'estimation du serveur diffère de la formule appliquée à la grille AFFICHÉE (la grille a changé depuis le
   * chargement, ou un type n'a plus de prix) : l'écran le dit au lieu de montrer deux chiffres qui se contredisent.
   */
  mismatch: boolean;
};

/**
 * Lit la réponse de `POST /estimations` et la confronte, charge par charge, à la formule de la facture appliquée à la
 * grille affichée (comparaison au millionième d'euro : le backend divise avec 256 chiffres significatifs).
 */
export function estimationView(
  estimation: ContractEstimation | undefined,
  lines: ChargeLine[],
  rows: PricingRow[],
): EstimationView | null {
  if (!estimation) return null;
  const monthlyOf = new Map(rows.map((row) => [row.reference, row.monthly]));
  const byLine = new Map<string, Ratio>();
  let mismatch = false;
  for (const request of estimation.requests ?? []) {
    const amount = parseDecimal(request.amount) ?? ZERO;
    if (request.name) byLine.set(request.name, amount);
    const line = lines.find((candidate) => candidate.id === request.name);
    const monthly = request.product_reference ? monthlyOf.get(request.product_reference) : undefined;
    if (!line || !monthly || !sameRatio(roundRatio(amount, 6), roundRatio(chargeCost(monthly, line), 6))) {
      mismatch = true;
    }
  }
  const total = parseDecimal(estimation.amount) ?? ZERO;
  const sum = [...byLine.values()].reduce(add, ZERO);
  if (!sameRatio(roundRatio(total, 6), roundRatio(sum, 6))) mismatch = true;
  return {
    byLine,
    total,
    currency: estimation.currency ?? rows[0]?.currency ?? 'EUR',
    mismatch,
  };
}

// --- affichage --------------------------------------------------------------------------------

/** Un montant en devise, `min`–`max` décimales (arrondi exact avant formatage). */
export function formatAmount(
  value: Ratio,
  currency: string,
  locale: string,
  min = 2,
  max = PRICE_DIGITS,
): string {
  const number = toNumber(value, max);
  try {
    return new Intl.NumberFormat(locale, {
      style: 'currency',
      currency,
      minimumFractionDigits: min,
      maximumFractionDigits: max,
    }).format(number);
  } catch {
    return `${number.toFixed(max)} ${currency}`;
  }
}

/**
 * « 512MB », « 8Gi », et surtout les OCTETS que rend le serveur (« 536870912B », `DataSize#toString`) → « 512 Mo »,
 * « 8 Go » (fr) ; une autre forme reste telle quelle. Délègue au formateur partagé des types d'instance.
 */
export function formatMemory(value: string | null, locale: string): string | null {
  return value ? formatDataSize(value, locale) : null;
}

let nextLine = 0;
/** Un identifiant de ligne, stable pendant la vie de l'écran (`Request.name`). */
export function newLineId(): string {
  nextLine += 1;
  return `charge-${nextLine}`;
}
