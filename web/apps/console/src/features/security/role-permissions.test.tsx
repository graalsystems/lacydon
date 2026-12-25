// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import '@/i18n';
import { PermissionsProvider } from '@/components/patterns/permissions-provider';
import { permissionCatalogueQuery, rolePermissionsQuery } from '@/api/queries';
import { createTestQueryClient, renderWithProviders, seedPermissions } from '@/test/render';
import { groupPermissions } from './permission-labels';
import { RolePermissions } from './role-permissions';

vi.mock('sonner', () => ({ toast: { error: vi.fn(), success: vi.fn() } }));

const CATALOGUE = ['/job/read', '/job/edit', '/secret/read'];

function screenOf({
  editable,
  admin,
  held = ['/job/read'],
}: {
  editable: boolean;
  admin: boolean;
  held?: string[];
}) {
  const client = createTestQueryClient();
  seedPermissions(client, {
    tenantId: 't1',
    resource: { type: 'tenant', id: 't1' },
    granted: admin ? ['/*'] : ['/role/delete'],
  });
  client.setQueryData(rolePermissionsQuery('t1', 'r1').queryKey, held);
  client.setQueryData(permissionCatalogueQuery('t1').queryKey, CATALOGUE);
  return renderWithProviders(
    <PermissionsProvider tenantId="t1">
      <RolePermissions tenantId="t1" roleId="r1" editable={editable} />
    </PermissionsProvider>,
    { client },
  );
}

const box = (permission: string) =>
  document.querySelector<HTMLElement>(`[role="checkbox"][data-permission="${permission}"]`)!;

afterEach(() => vi.unstubAllGlobals());

describe('groupPermissions', () => {
  it('groups by resource and reads the patterns of the built-in roles', () => {
    expect(groupPermissions(['/job/read', '/*', '/job/*'])).toEqual([
      {
        resource: 'job',
        permissions: [
          { permission: '/job/read', action: 'read' },
          { permission: '/job/*', action: '*' },
        ],
      },
      { resource: '*', permissions: [{ permission: '/*', action: '*' }] },
    ]);
  });
});

describe('RolePermissions', () => {
  it('sends the whole new list of a custom role', async () => {
    const fetch = vi.fn(async (_url: RequestInfo | URL, init?: RequestInit) => {
      return new Response(String(init?.body), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      });
    });
    vi.stubGlobal('fetch', fetch);
    screenOf({ editable: true, admin: true });

    expect(box('/job/read').getAttribute('aria-checked')).toBe('true');
    expect(screen.getByTestId('role-permissions-save').hasAttribute('disabled')).toBe(true);
    fireEvent.click(box('/secret/read'));
    fireEvent.click(screen.getByTestId('role-permissions-save'));

    await waitFor(() => expect(fetch).toHaveBeenCalled());
    const [url, init] = fetch.mock.calls[0]!;
    expect(String(url)).toContain('/roles/r1/permissions');
    expect(init?.method).toBe('PUT');
    expect(JSON.parse(String(init?.body))).toEqual(['/job/read', '/secret/read']);
  });

  it('lets a permission the catalogue no longer offers be seen and removed', async () => {
    const fetch = vi.fn(async (_url: RequestInfo | URL, init?: RequestInit) => {
      return new Response(String(init?.body), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      });
    });
    vi.stubGlobal('fetch', fetch);
    screenOf({ editable: true, admin: true, held: ['/job/read', '/retired/write'] });

    expect(box('/retired/write').getAttribute('aria-checked')).toBe('true');
    fireEvent.click(box('/retired/write'));
    // Unticked, it stays on screen until the role is saved.
    expect(box('/retired/write').getAttribute('aria-checked')).toBe('false');
    fireEvent.click(screen.getByTestId('role-permissions-save'));

    await waitFor(() => expect(fetch).toHaveBeenCalled());
    expect(JSON.parse(String(fetch.mock.calls[0]![1]?.body))).toEqual(['/job/read']);
  });

  it.each([
    ['a built-in role', { editable: false, admin: true }],
    ['someone who does not administer the organisation', { editable: true, admin: false }],
  ])('is read-only for %s, with readable labels', (_case, options) => {
    screenOf(options);
    expect(screen.queryByTestId('permission-picker')).toBeNull();
    expect(screen.queryByTestId('role-permissions-save')).toBeNull();
    expect(screen.getByTestId('role-permissions').textContent).toContain('Jobs');
  });
});
