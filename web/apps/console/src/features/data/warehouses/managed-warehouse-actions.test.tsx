// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { PermissionsProvider } from '@/components/patterns';
import i18n from '@/i18n';
import { resetRuntimeEnv } from '@/lib/env';
import { createTestQueryClient, renderWithProviders, seedPermissions, stubFetch } from '@/test/render';
import { WarehousePowerActions } from './managed-warehouse-actions';

const toasts = vi.hoisted(() => ({ success: vi.fn(), info: vi.fn(), error: vi.fn() }));
vi.mock('sonner', () => ({ toast: toasts }));

const TENANT = 'energie-demo';
const ID = 'dwh_engine';
const engine = (type: string, status: string) => ({
  id: ID,
  name: 'conso-sql',
  type: 'managed',
  status,
  infrastructure_id: 'inf_private',
  options: { type, host: 'dw-abc.graal-warehouses.svc' },
});

const restarted = vi.fn();

function render(warehouse: ReturnType<typeof engine>, granted = ['/datawarehouse/edit']) {
  const client = seedPermissions(createTestQueryClient(), {
    tenantId: TENANT,
    resource: { type: 'datawarehouse', id: ID },
    granted,
  });
  renderWithProviders(
    <PermissionsProvider tenantId={TENANT}>
      <WarehousePowerActions tenantId={TENANT} warehouse={warehouse} onRestartRequested={restarted} />
    </PermissionsProvider>,
    { client },
  );
}

const answer = (action: string, status: number, body: unknown = {}) =>
  stubFetch([{ match: new RegExp(`/datawarehouses/${ID}/${action}$`, 'u'), status, body }]);

const button = (testId: string) => screen.getByTestId(testId) as HTMLButtonElement;
const posted = () =>
  (fetch as unknown as { mock: { calls: [RequestInfo | URL][] } }).mock.calls
    .map(([url]) => String(url))
    .filter((url) => url.includes('/datawarehouses/'));

function confirmRestart() {
  fireEvent.click(button('warehouse-restart'));
  fireEvent.click(screen.getByTestId('warehouse-restart-dialog-confirm'));
}

describe('actions of a dedicated engine', () => {
  beforeEach(async () => {
    await i18n.changeLanguage('en');
    vi.clearAllMocks();
  });
  afterEach(() => {
    delete window.__GRAAL_ENV__;
    resetRuntimeEnv();
    vi.unstubAllGlobals();
  });

  it.each([
    ['running', { start: false, stop: true, restart: true }],
    ['starting', { start: false, stop: true, restart: false }],
    ['stopped', { start: true, stop: false, restart: false }],
    ['failed', { start: true, stop: true, restart: false }],
    ['unknown', { start: true, stop: true, restart: false }],
  ])('%s: only the actions that make sense are enabled', (status, enabled) => {
    render(engine('trino', status));
    expect({
      start: !button('warehouse-start').disabled,
      stop: !button('warehouse-stop').disabled,
      restart: !button('warehouse-restart').disabled,
    }).toEqual(enabled);
  });

  it('Restart is for a Trino only: the server refuses a Starburst', () => {
    render(engine('starburst', 'running'));
    expect(button('warehouse-stop').disabled).toBe(false);
    expect(screen.queryByTestId('warehouse-restart')).toBeNull();
  });

  it('without the edit permission, nothing can be asked', () => {
    render(engine('trino', 'running'), ['/datawarehouse/read']);
    expect(button('warehouse-stop').disabled).toBe(true);
    expect(button('warehouse-restart').disabled).toBe(true);
  });

  it('Restart asks first, says what happens, then reports the request', async () => {
    answer('rotate', 202);
    render(engine('trino', 'running'));
    fireEvent.click(button('warehouse-restart'));
    const dialog = screen.getByTestId('warehouse-restart-dialog').textContent;
    expect(dialog).toContain('Queries in progress are cut');
    expect(dialog).toContain('about a minute');
    expect(dialog).toContain('internal passwords are renewed');
    expect(posted()).toEqual([]);

    fireEvent.click(screen.getByTestId('warehouse-restart-dialog-confirm'));
    await waitFor(() => expect(toasts.success).toHaveBeenCalledWith('Restart of “conso-sql” requested.'));
    expect(posted()).toEqual([expect.stringMatching(/\/rotate$/u)]);
    expect(restarted).toHaveBeenCalledOnce();
    expect(screen.queryByTestId('warehouse-restart-dialog')).toBeNull();
  });

  it.each([
    [409, 'DATAWAREHOUSE_ROTATION_IN_PROGRESS', 'info', 'A restart is already in progress.'],
    [400, 'DATAWAREHOUSE_INVALID', 'error', 'The engine is not running: start it first.'],
    [501, 'feature_disabled', 'info', 'Restart is not available on this installation.'],
  ] as const)('Restart answered %i %s', async (status, code, level, message) => {
    answer('rotate', status, { code, message: 'technical' });
    render(engine('trino', 'running'));
    confirmRestart();
    await waitFor(() => expect(toasts[level]).toHaveBeenCalledWith(message));
    expect(toasts.success).not.toHaveBeenCalled();
    expect(restarted).not.toHaveBeenCalled();
  });

  it('a stop says nothing about a volume, which an engine does not have', async () => {
    answer('stop', 202);
    render(engine('trino', 'running'));
    fireEvent.click(button('warehouse-stop'));
    await waitFor(() => expect(toasts.success).toHaveBeenCalledWith('Stop of “conso-sql” requested.'));
  });

  it('a refused start speaks of the engine', async () => {
    answer('start', 500, { code: 'INTERNAL', reason: 'cluster unreachable' });
    render(engine('trino', 'stopped'));
    fireEvent.click(button('warehouse-start'));
    await waitFor(() =>
      expect(toasts.error).toHaveBeenCalledWith('The engine could not be started.', {
        description: 'cluster unreachable',
      }),
    );
  });
});
