// SPDX-License-Identifier: Apache-2.0
import type { AnyRouter } from '@tanstack/react-router';
import type { Crumb } from '@/components/shell/types';

/** Whether an address is a screen: the router falls back on a parent, and keeps the rest under `**`. */
export const isScreen = (router: AnyRouter) => (path: string) => {
  const [, params, route] = router.getMatchedRoutes(path);
  return Boolean(route) && !params['**'];
};

/**
 * Where each step above the current page leads, for the "…" menu of a folded path. The first step is the
 * section of the sidebar; the others are the nearest addresses above the current one that are screens
 * (`…/jobs/job_1/runs/run_2` has no screen at `…/runs`).
 */
export function withStepLinks(
  crumbs: Crumb[],
  pathname: string,
  section: string | undefined,
  exists: (path: string) => boolean,
): Crumb[] {
  const segments = pathname.split('/').filter(Boolean);
  const above: string[] = [];
  // Longest first, and never the tenant alone.
  for (let length = segments.length - 1; length > 1; length -= 1) {
    const path = `/${segments.slice(0, length).join('/')}`;
    if (exists(path)) above.push(path);
  }
  const links = crumbs.map((crumb) => ({ ...crumb }));
  for (let index = links.length - 2; index >= 0; index -= 1) {
    const step = links[index]!;
    const href = index === 0 && section ? section : above.shift();
    if (href) step.href ??= href;
  }
  return links;
}
