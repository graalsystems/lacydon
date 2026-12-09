// SPDX-License-Identifier: Apache-2.0
import type { TimelineTone } from '@/components/ui/timeline';

/**
 * Teinte du repère de chronologie d'un événement de run (job ou workflow). Les cinq types du
 * legacy (`prestart`, `started`, `prestop`, `complete`, `failed`) suivent la même grille que
 * `StatusBadge` : planifié = ambre, en cours = bleu, terminé = vert, échec = rouge ; un type
 * inconnu reste neutre plutôt que d'inventer un état.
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
