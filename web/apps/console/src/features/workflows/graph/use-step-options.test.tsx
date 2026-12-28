// SPDX-License-Identifier: Apache-2.0
import { QueryClientProvider } from '@tanstack/react-query';
import { renderHook, waitFor } from '@testing-library/react';
import type { ReactNode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { createTestQueryClient, stubFetch } from '@/test/render';
import type { OptionSource } from './step-types';
import { useStepOptions } from './use-step-options';

afterEach(() => vi.unstubAllGlobals());

describe('choices of a step field', () => {
  // The API gives 20 rows per page unless told otherwise: the choices used to stop there.
  it.each([
    ['devices', '/devices'],
    ['endpoints', '/projects/prj_conso/endpoints'],
  ] as const)('offers all the %s, not the first page', async (source: OptionSource, path) => {
    const rows = Array.from({ length: 120 }, (_, n) => ({ id: `r${n}`, name: `Row ${n}` }));
    const page = (number: number, size: number) => ({
      match: new RegExp(`${path}\\?page=${number}&size=${size}$`, 'u'),
      body: {
        content: rows.slice(number * size, (number + 1) * size),
        number,
        size,
        total: rows.length,
        pages: Math.ceil(rows.length / size),
      },
    });
    stubFetch([page(0, 20), page(0, 100), page(1, 100)]);
    const client = createTestQueryClient();
    const { result } = renderHook(
      () => useStepOptions('energie-demo', 'prj_conso', new Set([source]), undefined),
      {
        wrapper: ({ children }: { children: ReactNode }) => (
          <QueryClientProvider client={client}>{children}</QueryClientProvider>
        ),
      },
    );
    await waitFor(() => expect(result.current[source]).toBeDefined());
    expect(result.current[source]).toHaveLength(120);
    expect(result.current[source]?.at(-1)).toEqual({ value: 'r119', label: 'Row 119 · r119' });
  });
});
