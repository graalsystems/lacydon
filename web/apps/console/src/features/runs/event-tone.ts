// SPDX-License-Identifier: Apache-2.0
import type { TimelineTone } from '@/components/ui/timeline';

/**
 * Hue of the timeline marker of a run event (job or workflow). The five legacy types
 * (`prestart`, `started`, `prestop`, `complete`, `failed`) follow the same grid as
 * `StatusBadge`: scheduled = amber, running = blue, finished = green, failure = red; an unknown
 * type stays neutral rather than inventing a state.
 */
const TONES: Record<string, TimelineTone> = {
  prestart: 'scheduled',
  started: 'info',
  prestop: 'info',
  complete: 'success',
  failed: 'danger',
};

export function eventTone(type: string | undefined): TimelineTone {
  return (type && TONES[type]) || 'neutral';
}
