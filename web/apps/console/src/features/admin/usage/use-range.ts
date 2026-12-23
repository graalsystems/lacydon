// SPDX-License-Identifier: Apache-2.0
import { useMemo } from 'react';
import type { CostRange } from './usage-api';
import { rangeOf, type UsagePeriod } from './usage-model';

/** Same period for all the queries of a render (cache key stable within the day). */
export const useRange = (period: UsagePeriod): CostRange =>
  useMemo(() => rangeOf(period, new Date()), [period]);
