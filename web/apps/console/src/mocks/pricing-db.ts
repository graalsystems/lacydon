// SPDX-License-Identifier: Apache-2.0
import type { ContractInstanceTypeFull } from '@/features/admin/infrastructures/infrastructure-api';
import type { ContractEstimation, ContractPrice } from '@/features/billing/pricing/pricing-api';
import {
  add,
  mul,
  parseDecimal,
  perMinute,
  roundRatio,
  ZERO,
  type Ratio,
} from '@/features/billing/pricing/pricing-model';

/**
 * La VRAIE grille SaaS (ADR 0089), recopiée de `dev/billing/grille-saas.csv` — `pricing-db.test.ts` relit le CSV et
 * refuse tout écart. Colonnes : type de produit, type d'instance, prix MENSUEL stocké (`s_billing.price.amount`),
 * devise, prix d'une minute (la colonne qui fait foi du CSV, = mensuel ÷ 43 200).
 */
export const SAAS_GRID: readonly (readonly [string, string, string, string, string])[] = [
  ['INSTANCE', 'Standard_Development_D0_v1', '8.64', 'EUR', '0.0002'],
  ['INSTANCE', 'Standard_Development_D1_v1', '17.28', 'EUR', '0.0004'],
  ['INSTANCE', 'Standard_Development_D2_v1', '34.56', 'EUR', '0.0008'],
  ['INSTANCE', 'Standard_Compute_C0_v1', '34.56', 'EUR', '0.0008'],
  ['INSTANCE', 'Standard_Compute_C1_v1', '69.12', 'EUR', '0.0016'],
  ['INSTANCE', 'Standard_Compute_C2_v1', '138.24', 'EUR', '0.0032'],
  ['INSTANCE', 'Standard_Compute_C3_v1', '276.48', 'EUR', '0.0064'],
  ['INSTANCE', 'Standard_Compute_C4_v1', '552.96', 'EUR', '0.0128'],
  ['INSTANCE', 'Standard_General_G0_v1', '47.52', 'EUR', '0.0011'],
  ['INSTANCE', 'Standard_General_G1_v1', '95.04', 'EUR', '0.0022'],
  ['INSTANCE', 'Standard_General_G2_v1', '190.08', 'EUR', '0.0044'],
  ['INSTANCE', 'Standard_General_G3_v1', '380.16', 'EUR', '0.0088'],
  ['INSTANCE', 'Standard_General_G4_v1', '760.32', 'EUR', '0.0176'],
  ['INSTANCE', 'Standard_Memory_M0_v1', '60.48', 'EUR', '0.0014'],
  ['INSTANCE', 'Standard_Memory_M1_v1', '120.96', 'EUR', '0.0028'],
  ['INSTANCE', 'Standard_Memory_M2_v1', '241.92', 'EUR', '0.0056'],
  ['INSTANCE', 'Standard_Memory_M3_v1', '483.84', 'EUR', '0.0112'],
  ['INSTANCE', 'Standard_Memory_M4_v1', '967.68', 'EUR', '0.0224'],
  ['INSTANCE', 'Standard_GPU_N1_v1', '622.08', 'EUR', '0.0144'],
  ['INSTANCE', 'Standard_GPU_N2_v1', '1244.16', 'EUR', '0.0288'],
];

/** `GET /prices` : la grille dans la forme du contrat (`Price`, montant en chaîne comme `Amount`). */
export const PRICES: ContractPrice[] = SAAS_GRID.map(([type, reference, amount, currency], index) => ({
  id: `prc_${String(index + 1).padStart(2, '0')}`,
  product_type: type,
  product_reference: reference,
  amount: { amount, currency },
  created: '2026-10-26T00:00:00Z',
}));

/**
 * Le catalogue RÉEL des types d'instance (`s_system.instance_type` du contexte `graal` :
 * `data/graal/updates-0.5-data-instance_type.csv` + les deux GPU de `job-updates-1.16`). Le mock historique
 * (`INSTANCE_TYPES` de `db.ts`) porte d'autres noms, dont dépendent d'autres smokes : ce catalogue n'est servi par
 * `GET /instance-types` que sur demande, `sessionStorage['graal.mock.instance-catalog'] = 'graal'` (captures de la
 * page « Tarifs »). `pricing-db.test.ts` le compare au CSV du backend.
 */
export const GRAAL_INSTANCE_TYPES: ContractInstanceTypeFull[] = [
  {
    id: 'Standard_Development_D0_v1',
    family: 'development',
    generation: 1,
    cpus: 0.25,
    memory: '512MB',
    storage: '1GB',
    gpus: 0,
  },
  {
    id: 'Standard_Development_D1_v1',
    family: 'development',
    generation: 1,
    cpus: 0.5,
    memory: '1GB',
    storage: '2GB',
    gpus: 0,
  },
  {
    id: 'Standard_Development_D2_v1',
    family: 'development',
    generation: 1,
    cpus: 1,
    memory: '2GB',
    storage: '4GB',
    gpus: 0,
  },
  {
    id: 'Standard_General_G0_v1',
    family: 'general',
    generation: 1,
    cpus: 1,
    memory: '4GB',
    storage: '16GB',
    gpus: 0,
  },
  {
    id: 'Standard_General_G1_v1',
    family: 'general',
    generation: 1,
    cpus: 2,
    memory: '8GB',
    storage: '32GB',
    gpus: 0,
  },
  {
    id: 'Standard_General_G2_v1',
    family: 'general',
    generation: 1,
    cpus: 4,
    memory: '16GB',
    storage: '64GB',
    gpus: 0,
  },
  {
    id: 'Standard_General_G3_v1',
    family: 'general',
    generation: 1,
    cpus: 8,
    memory: '32GB',
    storage: '128GB',
    gpus: 0,
  },
  {
    id: 'Standard_General_G4_v1',
    family: 'general',
    generation: 1,
    cpus: 16,
    memory: '64GB',
    storage: '256GB',
    gpus: 0,
  },
  {
    id: 'Standard_Memory_M0_v1',
    family: 'memory-optimized',
    generation: 1,
    cpus: 1,
    memory: '8GB',
    storage: '16GB',
    gpus: 0,
  },
  {
    id: 'Standard_Memory_M1_v1',
    family: 'memory-optimized',
    generation: 1,
    cpus: 2,
    memory: '16GB',
    storage: '32GB',
    gpus: 0,
  },
  {
    id: 'Standard_Memory_M2_v1',
    family: 'memory-optimized',
    generation: 1,
    cpus: 4,
    memory: '32GB',
    storage: '64GB',
    gpus: 0,
  },
  {
    id: 'Standard_Memory_M3_v1',
    family: 'memory-optimized',
    generation: 1,
    cpus: 8,
    memory: '64GB',
    storage: '128GB',
    gpus: 0,
  },
  {
    id: 'Standard_Memory_M4_v1',
    family: 'memory-optimized',
    generation: 1,
    cpus: 16,
    memory: '128GB',
    storage: '256GB',
    gpus: 0,
  },
  {
    id: 'Standard_Compute_C0_v1',
    family: 'compute-optimized',
    generation: 1,
    cpus: 1,
    memory: '2GB',
    storage: '16GB',
    gpus: 0,
  },
  {
    id: 'Standard_Compute_C1_v1',
    family: 'compute-optimized',
    generation: 1,
    cpus: 2,
    memory: '4GB',
    storage: '32GB',
    gpus: 0,
  },
  {
    id: 'Standard_Compute_C2_v1',
    family: 'compute-optimized',
    generation: 1,
    cpus: 4,
    memory: '4GB',
    storage: '64GB',
    gpus: 0,
  },
  {
    id: 'Standard_Compute_C3_v1',
    family: 'compute-optimized',
    generation: 1,
    cpus: 8,
    memory: '16GB',
    storage: '128GB',
    gpus: 0,
  },
  {
    id: 'Standard_Compute_C4_v1',
    family: 'compute-optimized',
    generation: 1,
    cpus: 16,
    memory: '32GB',
    storage: '256GB',
    gpus: 0,
  },
  {
    id: 'Standard_GPU_N1_v1',
    family: 'gpu',
    generation: 1,
    cpus: 4,
    memory: '16GB',
    storage: '64GB',
    gpus: 1,
    gpu_memory: '16GB',
  },
  {
    id: 'Standard_GPU_N2_v1',
    family: 'gpu',
    generation: 1,
    cpus: 8,
    memory: '32GB',
    storage: '128GB',
    gpus: 2,
    gpu_memory: '32GB',
  },
];

export const MOCK_INSTANCE_CATALOG_KEY = 'graal.mock.instance-catalog';

/** Le catalogue réel est-il demandé (captures de la page « Tarifs ») ? */
export function graalCatalogRequested(): boolean {
  try {
    return (
      typeof sessionStorage !== 'undefined' && sessionStorage.getItem(MOCK_INSTANCE_CATALOG_KEY) === 'graal'
    );
  } catch {
    return false;
  }
}

/** Un rationnel en chaîne décimale (12 décimales au plus, zéros de queue retirés) : la grille donne des quotients finis. */
export function decimalText(value: Ratio): string {
  const rounded = roundRatio(value, 12);
  const negative = rounded.n < 0n;
  const digits = (negative ? -rounded.n : rounded.n).toString().padStart(13, '0');
  const units = digits.slice(0, -12);
  const fraction = digits.slice(-12).replace(/0+$/u, '');
  return `${negative ? '-' : ''}${units}${fraction ? `.${fraction}` : ''}`;
}

/**
 * `POST /estimations`, comme `CostManager.getEstimation` : chaque demande vaut prix mensuel ÷ 43 200 × quantité pour
 * un type d'instance tarifé, 0 pour un produit sans prix (le backend journalise « Price not found » et compte 0) ;
 * le total est la somme. Les montants sont rendus en chaîne, comme `Amount` au contrat.
 */
export function estimate(input: ContractEstimation, prices: ContractPrice[] = PRICES): ContractEstimation {
  const monthly = new Map(prices.map((price) => [`${price.product_type}/${price.product_reference}`, price]));
  let total: Ratio = ZERO;
  const requests = (input.requests ?? []).map((request) => {
    const price = monthly.get(`${request.product_type ?? ''}/${request.product_reference ?? ''}`);
    const quantity = parseDecimal(request.quantity ?? 0) ?? ZERO;
    const amount = price ? mul(perMinute(parseDecimal(price.amount?.amount) ?? ZERO), quantity) : ZERO;
    total = add(total, amount);
    return { ...request, amount: decimalText(amount), currency: 'EUR' };
  });
  return { requests, amount: decimalText(total), currency: 'EUR' };
}
