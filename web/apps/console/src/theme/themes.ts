// SPDX-License-Identifier: Apache-2.0
import { DEFAULT_MODE, MODES, type Mode } from '@graalsystems/tokens';

/**
 * The console's themes (no color here: the values live in @graalsystems/tokens and
 * @graalsystems/themes). The theme is applied through <html data-theme="…" data-mode="…">.
 *
 * A single theme: `graal-night`, the "electric night" direction of the design system (square corners,
 * tinted rules). A saved identifier that is no longer in this list — including `graal`, the Graphite
 * theme from before the migration to the design system — falls back to DEFAULT_THEME (`isThemeId`). The
 * list remains an array: the entry of a deployment theme (`deployment-theme.ts`) or of a white label
 * does not change the mechanism.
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
