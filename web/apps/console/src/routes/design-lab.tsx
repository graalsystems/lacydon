// SPDX-License-Identifier: Apache-2.0
import { createFileRoute, useNavigate } from '@tanstack/react-router';
import { DesignLab, isLabView, type LabView } from '@/features/design-lab/design-lab';
import { LANGUAGES, type Language } from '@/i18n';
import { DEFAULT_MODE, DEFAULT_THEME, isMode, isThemeId, type Mode, type ThemeId } from '@/theme/themes';

type LabSearch = { theme: ThemeId; mode: Mode; view: LabView; lang: Language; bare: boolean };

/**
 * /design-lab — design studio, DEV ONLY.
 * Excluded from the production bundle by `routeFileIgnorePattern: 'design-lab'` (vite.config.ts);
 * to build it on purpose: `GRAAL_DESIGN_LAB=1 pnpm -C apps/console build`.
 * All the state is in the URL → the Playwright screenshots are deterministic.
 */
export const Route = createFileRoute('/design-lab')({
  validateSearch: (search: Record<string, unknown>): LabSearch => ({
    theme: isThemeId(search['theme']) ? search['theme'] : DEFAULT_THEME,
    mode: isMode(search['mode']) ? search['mode'] : DEFAULT_MODE,
    view: isLabView(search['view']) ? search['view'] : 'jobs',
    lang: LANGUAGES.includes(search['lang'] as Language) ? (search['lang'] as Language) : 'fr',
    // TanStack Router de-JSONifies the values: `bare=1` arrives as a number, `bare=true` as a boolean.
    bare: ['1', 1, true, 'true'].includes(search['bare'] as string | number | boolean),
  }),
  component: DesignLabRoute,
});

function DesignLabRoute() {
  const search = Route.useSearch();
  const navigate = useNavigate({ from: Route.fullPath });
  return (
    <DesignLab
      {...search}
      onChange={(next) => void navigate({ search: (previous) => ({ ...previous, ...next }), replace: true })}
    />
  );
}
