// SPDX-License-Identifier: Apache-2.0
/**
 * Color of a project (`badge` field of the `Project` schema), feedback from Vincent of 2026-11-06: a
 * palette of swatches instead of a drop-down of six tones.
 *
 * The STORED value remains a tone name, never a color: the six values already written
 * (`primary`, `info`, `success`, `warning`, `danger`, `neutral`) keep their rendering, four
 * are added. An unknown value (`#1a2b3c` marker of the old console) renders as neutral and
 * is rewritten only if another color is chosen.
 *
 * Each swatch is an existing TOKEN (`@graalsystems/tokens`), no written value. Excluded:
 *   - `agent` (fuchsia), reserved to AI agents;
 *   - `chart-4` (dataviz orange), below 3:1 on the Project block in light mode (2.75:1);
 *   - `chart-2`, a second blue too close to `info` (and only 3.12:1 in light mode);
 *   - the `*-text` and `*-subtle` ones, which duplicate the hues below.
 * Contrast MEASURED by `e2e/project-overview.spec.ts`: each swatch ≥ 3:1 (WCAG 1.4.11) on the
 * background of the sidebar Project block, in light and dark (by computation, on the tokens: 3.18:1
 * at the tightest, `scheduled` in light; 3.61:1 for `signal` in dark).
 *
 * The labels name a HUE ("Green"), not a status: the color of a project says nothing about
 * its state.
 */
export const PROJECT_COLORS = [
  { value: 'primary', tone: 'bg-signal', labelKey: 'projectColor.colors.primary' },
  { value: 'info', tone: 'bg-info', labelKey: 'projectColor.colors.info' },
  { value: 'teal', tone: 'bg-chart-5', labelKey: 'projectColor.colors.teal' },
  { value: 'success', tone: 'bg-success', labelKey: 'projectColor.colors.success' },
  { value: 'lime', tone: 'bg-chart-1', labelKey: 'projectColor.colors.lime' },
  { value: 'amber', tone: 'bg-scheduled', labelKey: 'projectColor.colors.amber' },
  { value: 'warning', tone: 'bg-warning', labelKey: 'projectColor.colors.warning' },
  { value: 'danger', tone: 'bg-danger', labelKey: 'projectColor.colors.danger' },
  { value: 'pink', tone: 'bg-chart-3', labelKey: 'projectColor.colors.pink' },
  { value: 'neutral', tone: 'bg-muted-foreground', labelKey: 'projectColor.colors.neutral' },
] as const;

export type ProjectColor = (typeof PROJECT_COLORS)[number]['value'];

/** Color of a project that has none (or whose value is not in the palette). */
export const DEFAULT_PROJECT_COLOR: ProjectColor = 'neutral';

export const isProjectColor = (value: unknown): value is ProjectColor =>
  PROJECT_COLORS.some((color) => color.value === value);

/** Fill class (`bg-*`) of a project's swatch; neutral for a value outside the palette. */
export const projectColorTone = (badge: string | null | undefined): string =>
  PROJECT_COLORS.find((color) => color.value === badge)?.tone ?? 'bg-muted-foreground';
