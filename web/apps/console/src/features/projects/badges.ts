// SPDX-License-Identifier: Apache-2.0
/**
 * Repères visuels d'un projet (champ `badge` du schéma `Project`). La palette vit dans
 * `lib/project-colors.ts` : la barre latérale (`components/shell`) la lit aussi. Couleurs par tokens
 * uniquement : la valeur stockée est un nom de ton, jamais une couleur.
 */
import { PROJECT_COLORS, projectColorTone } from '@/lib/project-colors';

export const PROJECT_BADGES = PROJECT_COLORS;

export const projectBadgeTone = projectColorTone;
