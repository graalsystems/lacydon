// SPDX-License-Identifier: Apache-2.0
import { screen } from '@testing-library/react';
import type { AnchorHTMLAttributes, ReactNode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { PermissionsProvider } from '@/components/patterns/permissions-provider';
import { ResourceAccess } from '@/features/access/assignment-lists';
import i18n from '@/i18n';
import { renderWithProviders, stubFetch } from '@/test/render';
import { activeRows, isExpired } from './expiry';

vi.mock('@tanstack/react-router', () => ({
  Link: ({
    to,
    children,
    ...rest
  }: AnchorHTMLAttributes<HTMLAnchorElement> & { to: string; children?: ReactNode }) => (
    <a {...rest} href={to}>
      {children}
    </a>
  ),
  useNavigate: () => vi.fn(),
}));

afterEach(() => vi.unstubAllGlobals());

const row = (id: string, extra: { expires_at?: string; expired?: boolean }) => ({
  assignment: {
    id,
    principal_type: 'user',
    principal_id: `usr_${id}`,
    role_id: 'rol',
    resource_type: 'project',
    resource_id: 'prj',
    ...extra,
  },
  role: { id: 'rol', name: 'Project Reader' },
  principal: { id: `usr_${id}`, username: id },
});

const PERMANENT = row('permanent', {});
const DATED = row('dated', { expires_at: '2999-01-01T00:00:00Z' });
const ENDED = row('ended', { expires_at: '2020-01-01T00:00:00Z', expired: true });

describe('end date of an assignment (ADR 0134)', () => {
  it('is expired past its date, even before the API says so', () => {
    expect(isExpired(PERMANENT.assignment)).toBe(false);
    expect(isExpired(DATED.assignment)).toBe(false);
    expect(isExpired(ENDED.assignment)).toBe(true);
    expect(isExpired({ expires_at: '2020-01-01T00:00:00Z' })).toBe(true);
    expect(activeRows([PERMANENT, DATED, ENDED])).toEqual([PERMANENT, DATED]);
  });

  it('the list of a resource shows the date, and greys an expired row with the word', async () => {
    stubFetch([
      { match: /\/assignments/u, body: [PERMANENT, DATED, ENDED] },
      { match: /\/me$/u, body: { id: 'usr_camille' } },
      { match: /\/permissions/u, body: [] },
    ]);
    const { container } = renderWithProviders(
      <PermissionsProvider tenantId="t">
        <ResourceAccess
          tenantId="t"
          resource={{ type: 'project', id: 'prj' }}
          title="Members"
          empty={{ title: 'none' }}
        />
      </PermissionsProvider>,
    );
    expect(await screen.findByText(i18n.t('security.assignments.expired'))).toBeTruthy();
    const line = (id: string) => container.querySelector(`[data-row-id="${id}"]`);
    expect(line('permanent')?.textContent).toContain(i18n.t('security.assignments.noEnd'));
    expect(line('dated')?.textContent).toContain('2999');
    expect(line('dated')?.textContent).not.toContain(i18n.t('security.assignments.expired'));
    expect(line('ended')?.textContent).toContain(i18n.t('security.assignments.expired'));
    expect(line('ended')?.className).toContain('[&_td]:text-muted-foreground');
    expect(line('dated')?.className).not.toContain('[&_td]:text-muted-foreground');
  });
});
