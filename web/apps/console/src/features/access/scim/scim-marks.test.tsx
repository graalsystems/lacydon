// SPDX-License-Identifier: Apache-2.0
import { screen, waitFor } from '@testing-library/react';
import type { AnchorHTMLAttributes, ReactNode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { PermissionsProvider } from '@/components/patterns/permissions-provider';
import i18n from '@/i18n';
import { createTestQueryClient, renderWithProviders, seedPermissions, stubFetch } from '@/test/render';
import { accessKeys, type ContractGroup, type ContractMember } from '../access-api';
import { GrantForm } from '../grant-form';
import { GroupDetailPage } from '../groups/group-pages';
import { GroupsPage } from '../groups/groups-page';
import { MembersPage } from '../members/members-page';

// Pas de routeur dans les tests d'écran : un lien rend son adresse.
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

const TENANT = 'energie-demo';
const SCIM_GROUP: ContractGroup = {
  id: 'grp_entra_analystes',
  name: 'Analystes Énergie',
  metadata: { origin: 'scim', external_id: '4d7a1c2e-8f3b-4e6d-9a0c-5b1e7f2d3c48' },
  locked: false,
};
const LOCAL_GROUP: ContractGroup = { id: 'grp_data_team', name: 'data-team', locked: false };
const SCIM_MEMBER: ContractMember = {
  id: 'usr_ines_moreau',
  username: 'ines.moreau',
  firstname: 'Inès',
  lastname: 'Moreau',
  origin: 'scim',
  metadata: { external_id: '9b2e4f60-3c1d-4a8e-b7f5-2d6c8e0a1f34' },
};
const LOCAL_MEMBER: ContractMember = { id: 'usr_yanis', username: 'yanis.benali', origin: 'keycloak' };

/** Droits posés AVANT le rendu (`/group/delete` sur le groupe) : `Can` est armé dès le premier rendu. */
function renderGroup(group: ContractGroup) {
  const client = seedPermissions(createTestQueryClient(), {
    tenantId: TENANT,
    resource: { type: 'group', id: group.id ?? '' },
    granted: ['/group/delete', '/group/edit'],
  });
  client.setQueryData(accessKeys.group(TENANT, group.id ?? ''), group);
  stubFetch([{ match: /\/assignments/u, body: [] }]);
  return renderWithProviders(
    <PermissionsProvider tenantId={TENANT}>
      <GroupDetailPage tenantId={TENANT} groupId={group.id ?? ''} tab="summary" onTabChange={vi.fn()} />
    </PermissionsProvider>,
    { client },
  );
}

describe('ADR 0121 — marques SCIM et groupe en lecture seule', () => {
  it('un groupe SCIM : badge, explication, AUCUN geste de suppression', () => {
    renderGroup(SCIM_GROUP);
    expect(screen.getByTestId('group-scim')).toBeTruthy();
    expect(screen.getByTestId('group-scim-note').textContent).toBe(i18n.t('access.scim.group.readOnly'));
    expect(screen.queryByTestId('group-delete')).toBeNull();
    expect(screen.queryByTestId('group-members-note')).toBeNull();
  });

  it('un groupe interne garde sa suppression et n’a pas de badge (témoin)', () => {
    renderGroup(LOCAL_GROUP);
    expect(screen.queryByTestId('group-scim')).toBeNull();
    expect(screen.queryByTestId('group-scim-note')).toBeNull();
    expect(screen.getByTestId('group-delete')).toBeTruthy();
  });

  it('la liste des groupes porte le badge « SCIM » sur le seul groupe provisionné', async () => {
    stubFetch([
      { match: /\/groups$/u, body: [SCIM_GROUP, LOCAL_GROUP] },
      { match: /\/assignments/u, body: [] },
      { match: /\/me$/u, body: { id: 'usr_camille' } },
      { match: /\/permissions/u, body: [] },
    ]);
    renderWithProviders(
      <PermissionsProvider tenantId={TENANT}>
        <GroupsPage tenantId={TENANT} />
      </PermissionsProvider>,
    );
    expect(await screen.findByTestId('group-scim-grp_entra_analystes')).toBeTruthy();
    expect(screen.queryByTestId('group-scim-grp_data_team')).toBeNull();
  });

  it('la liste des membres porte le badge « SCIM » à la place de l’origine brute', async () => {
    stubFetch([
      { match: /\/users$/u, body: [SCIM_MEMBER, LOCAL_MEMBER] },
      { match: /\/me$/u, body: { id: 'usr_camille' } },
      { match: /\/permissions/u, body: [] },
    ]);
    renderWithProviders(
      <PermissionsProvider tenantId={TENANT}>
        <MembersPage tenantId={TENANT} />
      </PermissionsProvider>,
    );
    const badge = await screen.findByTestId('member-scim-usr_ines_moreau');
    expect(badge.textContent).toBe('SCIM');
    expect(screen.queryByTestId('member-scim-usr_yanis')).toBeNull();
    expect(screen.getByText('keycloak')).toBeTruthy();
  });
});

describe('ADR 0121 §5 — « Ajouter un membre » d’un Project Owner', () => {
  it('sans `/user/read` ni `/group/read`, le formulaire demande quand même l’annuaire et propose personnes et groupes', async () => {
    stubFetch([
      { match: /\/users$/u, body: [SCIM_MEMBER, LOCAL_MEMBER] },
      { match: /\/groups$/u, body: [SCIM_GROUP, LOCAL_GROUP] },
      { match: /\/identities/u, body: [] },
      { match: /\/applications/u, body: [] },
      { match: /\/roles/u, body: [{ id: 'rol_project_reader', name: 'Project Reader' }] },
      { match: /\/me$/u, body: { id: 'usr_lead' } },
      { match: /\/permissions/u, body: ['/project/grant'] },
    ]);
    const client = seedPermissions(createTestQueryClient(), {
      tenantId: TENANT,
      userId: 'usr_lead',
      resource: { type: 'project', id: 'prj_conso' },
      granted: ['/project/grant'],
    });
    renderWithProviders(
      <PermissionsProvider tenantId={TENANT}>
        <GrantForm tenantId={TENANT} resource={{ type: 'project', id: 'prj_conso' }} onDone={vi.fn()} />
      </PermissionsProvider>,
      { client },
    );
    // Le formulaire est armé (droit `/project/grant` seul) et les deux listes de l'annuaire sont demandées.
    const submit = await screen.findByTestId('grant-form-submit');
    expect(submit.hasAttribute('disabled')).toBe(false);
    const asked = (fetch as unknown as { mock: { calls: [RequestInfo | URL][] } }).mock.calls.map(
      ([url]) => new URL(String(url), 'http://localhost').pathname,
    );
    expect(asked).toContain('/api/v1/users');
    expect(asked).toContain('/api/v1/groups');
    // L'annuaire servi au sélecteur comprend Inès, provisionnée par SCIM et jamais connectée.
    await waitFor(() => expect(client.getQueryData(accessKeys.groups(TENANT))).toBeDefined());
    expect(client.getQueryData(accessKeys.members(TENANT))).toEqual([SCIM_MEMBER, LOCAL_MEMBER]);
  });
});
