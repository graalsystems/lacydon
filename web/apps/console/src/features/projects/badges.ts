// SPDX-License-Identifier: Apache-2.0
/**
 * Visual markers of a project (`badge` field of the `Project` schema). The palette lives in
 * `lib/project-colors.ts`: the sidebar (`components/shell`) reads it too. Colors through tokens
 * only: the stored value is a tone name, never a color.
 */
import { PROJECT_COLORS, projectColorTone } from '@/lib/project-colors';

export const PROJECT_BADGES = PROJECT_COLORS;

export const projectBadgeTone = projectColorTone;
