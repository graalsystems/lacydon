// SPDX-License-Identifier: Apache-2.0
import { createMemoryHistory, createRootRoute, createRouter, RouterProvider } from '@tanstack/react-router';
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import i18n from '@/i18n';
import { resetRuntimeEnv } from '@/lib/env';
import { renderWithProviders, stubFetch } from '@/test/render';
import { ConnectBiTool } from './connect-bi-tool';

const ENDPOINT = { host: 'sql.example.org', port: 443, catalog: 'iceberg', user_name: 'graal' };

const render = () => {
  const router = createRouter({
    routeTree: createRootRoute({ component: () => <ConnectBiTool tenantId="energie-demo" /> }),
    history: createMemoryHistory({ initialEntries: ['/'] }),
  });
  return renderWithProviders(<RouterProvider router={router as never} />);
};

afterEach(() => {
  vi.unstubAllGlobals();
  resetRuntimeEnv();
});

describe('ConnectBiTool', () => {
  it('gives the address, the JDBC URL and the way to a token', async () => {
    await i18n.changeLanguage('en');
    stubFetch([{ match: /\/me\/sql-endpoint/u, body: ENDPOINT }]);
    render();
    fireEvent.click(await screen.findByTestId('connect-bi-tool'));
    const dialog = await screen.findByTestId('connect-bi-tool-dialog');
    expect(dialog.textContent).toContain('jdbc:trino://sql.example.org:443/iceberg?SSL=true');
    expect(screen.getByRole('link', { name: 'Create one in your preferences' }).getAttribute('href')).toBe(
      '/energie-demo/preferences',
    );
    expect(screen.queryByRole('alert')).toBeNull();
  });

  it('shows nothing where the endpoint is not served', async () => {
    const answered = vi.fn();
    stubFetch([{ match: /\/me\/sql-endpoint/u, body: { code: 'feature_disabled' }, status: 501 }]);
    const fetched = globalThis.fetch;
    vi.stubGlobal('fetch', async (...args: Parameters<typeof fetch>) => {
      const response = await fetched(...args);
      answered();
      return response;
    });
    render();
    await waitFor(() => expect(answered).toHaveBeenCalled());
    expect(screen.queryByTestId('connect-bi-tool')).toBeNull();
  });
});
