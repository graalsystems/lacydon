// SPDX-License-Identifier: Apache-2.0
import { useMemo } from 'react';
import type { CostRange } from './usage-api';
import { rangeOf, type UsagePeriod } from './usage-model';

/** Même période pour toutes les requêtes d'un rendu (clé de cache stable dans la journée). */
export const useRange = (period: UsagePeriod): CostRange =>
  useMemo(() => rangeOf(period, new Date()), [period]);
