// SPDX-License-Identifier: Apache-2.0
import type { ContractInstanceTypeFull } from '@/features/admin/infrastructures/infrastructure-api';
import { formatDataSize } from '@/lib/instance-type-format';
import type { ContractEstimation, ContractPrice } from './pricing-api';

/**
 * Pure computations of the "Rates" page (ADR 0089), tested by `pricing-model.test.ts`.
 *
 * The rule is that of the invoice, and there is only one:
 *   - `s_billing.price` stores the MONTHLY price of an instance type;
 *   - the price of one minute = monthly ÷ 43,200 (backend `Constants.MINUTES_IN_MONTH`: 30 × 24 × 60);
 *   - a workload (run, workspace, endpoint) is counted in STARTED minutes, from the actual start to the end
 *     (`RunUsage.billedMinutes`, `EventManager.computeUsageForDuration`: ⌈seconds ÷ 60⌉), multiplied by its
 *     number of instances (`Usage.quantity = minutes × instances`);
 *   - cost = minute price × quantity (`CostManager.computeCostFromUsage`, `InvoiceManager.items`, which then
 *     rounds each invoice line to the cent).
 *
 * The TOTAL displayed comes from the backend (`POST /estimations`, same computation as `CostManager`); the formula
 * here is used to display the price list and to check that the estimate received matches the displayed list.
 *
 * Amounts are computed in EXACT DECIMAL (`bigint` integers), never in floating point: 69.12 ÷ 43,200 is 0.0016,
 * not 0.0016000000000000003.
 */

/** `graal.systems.billing.Constants.MINUTES_IN_MONTH` (30 × 24 × 60). */
export const MINUTES_IN_MONTH = 43_200;
/** Display rounding of a per-minute price. */
export const PRICE_DIGITS = 4;
/** One hour, one day: the calculator's duration shortcuts. */
export const MINUTES_PER_HOUR = 60;
export const MINUTES_PER_DAY = 1_440;

// --- exact decimal ----------------------------------------------------------------------------

/** A rational number `n / d` (d > 0). */
export type Ratio = { n: bigint; d: bigint };

const TEN = 10n;
const pow10 = (exponent: number): bigint => TEN ** BigInt(exponent);

/**
 * Reads a backend amount: `BigDecimal` serialized as a JSON number (`JavaxMoneyModule`), or as a string (the
 * contract declares `amount: string`). Exponential notation accepted (`2E-4`). `null` if it is not a decimal.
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

/** Round to nearest, half away from zero (the invoice's `RoundingMode.HALF_UP`), to `digits` decimals. */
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

/** Exact equality of two rationals. */
export const sameRatio = (a: Ratio, b: Ratio): boolean => a.n * b.d === b.n * a.d;

/** A ROUNDED rational (≤ 15 significant digits) as `number`, for `Intl.NumberFormat`. */
export function toNumber(value: Ratio, digits = 6): number {
  const rounded = roundRatio(value, digits);
  return Number(rounded.n) / Number(rounded.d);
}

// --- grille -----------------------------------------------------------------------------------

/** The price of ONE instance minute: monthly ÷ 43,200. */
export const perMinute = (monthly: Ratio): Ratio => mul(monthly, ratio(1n, BigInt(MINUTES_IN_MONTH)));

/** The price of one hour: 60 minutes. */
export const perHour = (monthly: Ratio): Ratio => mul(perMinute(monthly), ratio(BigInt(MINUTES_PER_HOUR)));

export type PricingRow = {
  /** The instance type (`product_reference`), key of the usage and of the price list. */
  reference: string;
  family: string | null;
  cpus: number | null;
  memory: string | null;
  gpus: number | null;
  gpuMemory: string | null;
  /** Absent from the instance type catalog: unknown size (the price stays true). */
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
 * The displayed price list: the `INSTANCE` prices, each with the size of its type (`GET /instance-types`). A price
 * without a readable amount is discarded (never an invented 0). Order: family, then vCPU, then name.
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

/** Prices that are not instances (outbound traffic, logs, support): their unit is not the minute. */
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
  /** Chosen instance type; empty = incomplete line. */
  reference: string;
  instances: number;
  minutes: number;
};

/** A duration typed in minutes: integer, STARTED minute counted (2.1 min → 3), never negative. */
export function billedMinutes(minutes: number): number {
  if (!Number.isFinite(minutes) || minutes <= 0) return 0;
  return Math.ceil(minutes - 1e-9);
}

/** A number of instances: integer ≥ 0. */
export function instancesOf(instances: number): number {
  if (!Number.isFinite(instances) || instances <= 0) return 0;
  return Math.floor(instances);
}

/** The billed quantity of a workload: started minutes × instances (`Usage.quantity`). */
export const quantityOf = (line: ChargeLine): number =>
  billedMinutes(line.minutes) * instancesOf(line.instances);

/** A line that costs something: priced type, at least one minute and one instance. */
export const isComplete = (line: ChargeLine, priced: ReadonlySet<string>): boolean =>
  priced.has(line.reference) && quantityOf(line) > 0;

/** The cost of a workload by the invoice formula: monthly × quantity ÷ 43,200. */
export function chargeCost(monthly: Ratio, line: ChargeLine): Ratio {
  return mul(perMinute(monthly), ratio(BigInt(quantityOf(line))));
}

/** The cost of ONE minute of the workload (all its instances). */
export function chargePerMinute(monthly: Ratio, line: ChargeLine): Ratio {
  return mul(perMinute(monthly), ratio(BigInt(instancesOf(line.instances))));
}

/** The estimate request (`POST /estimations`): one request per complete workload, in line order. */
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
  /** Amount of each workload, by line id (`Request.name`), as computed by the backend. */
  byLine: Map<string, Ratio>;
  total: Ratio;
  currency: string;
  /**
   * The server's estimate differs from the formula applied to the DISPLAYED price list (the list has changed since
   * loading, or a type no longer has a price): the screen says so instead of showing two contradictory figures.
   */
  mismatch: boolean;
};

/**
 * Reads the response of `POST /estimations` and compares it, workload by workload, with the invoice formula applied
 * to the displayed price list (comparison to the millionth of a euro: the backend divides with 256 significant
 * digits).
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

// --- display --------------------------------------------------------------------------------

/** An amount in a currency, `min`–`max` decimals (exact rounding before formatting). */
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
 * "512MB", "8Gi", and above all the BYTES the server returns ("536870912B", `DataSize#toString`) → "512 MB",
 * "8 GB" (fr); another form stays as is. Delegates to the shared formatter of instance types.
 */
export function formatMemory(value: string | null, locale: string): string | null {
  return value ? formatDataSize(value, locale) : null;
}

let nextLine = 0;
/** A line identifier, stable for the life of the screen (`Request.name`). */
export function newLineId(): string {
  nextLine += 1;
  return `charge-${nextLine}`;
}
