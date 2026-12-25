// SPDX-License-Identifier: Apache-2.0
import { renderHook } from '@testing-library/react';
import { QueryClientProvider } from '@tanstack/react-query';
import type { ReactNode } from 'react';
import { describe, expect, it, vi } from 'vitest';
import { createTestQueryClient } from '@/test/render';
import { useModuleNavEntries } from './use-module-nav';
import { useModuleTableTabs } from './use-module-table-tabs';

/** The console as it is built by default. */
describe('console without add-on module', () => {
  it('asks the server nothing and adds nothing', async () => {
    const fetch = vi.fn();
    vi.stubGlobal('fetch', fetch);
    const client = createTestQueryClient();
    const wrapper = ({ children }: { children: ReactNode }) => (
      <QueryClientProvider client={client}>{children}</QueryClientProvider>
    );
    const { result } = renderHook(
      () => [
        useModuleNavEntries('t', undefined),
        useModuleTableTabs('t', { level: 'table', layer: 'l', database: 'd', table: 't' }, undefined),
      ],
      { wrapper },
    );
    await new Promise((resolve) => setTimeout(resolve, 20));
    expect(result.current).toEqual([[], []]);
    expect(fetch).not.toHaveBeenCalled();
    vi.unstubAllGlobals();
  });
});
