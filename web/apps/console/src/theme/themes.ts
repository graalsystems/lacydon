// SPDX-License-Identifier: Apache-2.0
import { DEFAULT_MODE, MODES, type Mode } from '@graalsystems/tokens';

/**
 * Les thèmes de la console (aucune couleur ici : les valeurs vivent dans @graalsystems/tokens et
 * @graalsystems/themes). Le thème s'applique via <html data-theme="…" data-mode="…">.
 *
 * Un seul thème : `graal-night`, la direction « nuit électrique » du design system (angles droits,
 * filets teintés). Un identifiant mémorisé qui n'est plus dans cette liste — dont `graal`, le thème
 * Graphite d'avant la migration sur le design system — retombe sur DEFAULT_THEME (`isThemeId`). La
 * liste reste un tableau : l'entrée d'un thème de déploiement (`deployment-theme.ts`) ou d'une marque
 * blanche ne change pas le mécanisme.
 */
export const THEMES = [{ id: 'graal-night', letter: 'N', name: 'Graal Night', recommended: true }] as const;

export type ThemeId = (typeof THEMES)[number]['id'];

export { DEFAULT_MODE, MODES, type Mode };
export const DEFAULT_THEME: ThemeId = 'graal-night';

export function isThemeId(value: unknown): value is ThemeId {
  return THEMES.some((theme) => theme.id === value);
}

export function isMode(value: unknown): value is Mode {
  return MODES.some((mode) => mode === value);
}
