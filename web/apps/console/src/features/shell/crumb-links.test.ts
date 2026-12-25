// SPDX-License-Identifier: Apache-2.0
import { createMemoryHistory, createRouter } from '@tanstack/react-router';
import { describe, expect, it } from 'vitest';
import { routeTree } from '@/routeTree.gen';
import { isScreen, withStepLinks } from './crumb-links';

const router = createRouter({ routeTree, history: createMemoryHistory() });

/** The links of a path of `count` steps at this address, the first one leading to `section`. */
const links = (pathname: string, count: number, section?: string) =>
  withStepLinks(
    Array.from({ length: count }, (_, index) => ({ label: index })),
    pathname,
    section,
    isScreen(router),
  ).map((crumb) => crumb.href);

describe('withStepLinks', () => {
  it('follows the address of a catalog field, step by step', () => {
    expect(links('/acme/catalog/raw/db/table/field', 5, '/acme/catalog')).toEqual([
      '/acme/catalog',
      '/acme/catalog/raw',
      '/acme/catalog/raw/db',
      '/acme/catalog/raw/db/table',
      undefined,
    ]);
  });

  it('skips the addresses that are no screen', () => {
    expect(links('/acme/projects/p/jobs/j/runs/r', 3, '/acme/projects/p/jobs')).toEqual([
      '/acme/projects/p/jobs',
      '/acme/projects/p/jobs/j',
      undefined,
    ]);
    expect(links('/acme/sql/w/tables/t', 3, '/acme/sql')).toEqual(['/acme/sql', '/acme/sql/w', undefined]);
    expect(links('/acme/runtimes/r/builds/b', 3)).toEqual(['/acme/runtimes', '/acme/runtimes/r', undefined]);
  });

  it('leads the first step to the section of the sidebar, wherever the address is', () => {
    expect(links('/acme/identity-providers', 2, '/acme/members')).toEqual(['/acme/members', undefined]);
  });
});
