// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke tests of the **console L4 lot — Access and governance** (27/09 review: §4 front-end side of C11, C15, C20,
 * §1 "Console"): agent and API tokens (creation with the secret shown ONCE, then the
 * `claude mcp add` snippet), secrets (never shown again), libraries, project members, users,
 * groups, identity providers.
 *
 * Repository definition of done: every route renders **without a single console error**, and leaves
 * an `l4-*.png` capture in `docs/design/routes/`. Everything goes through MSW, whose responses carry
 * the secret values that the backend returns (`src/mocks/access-db.ts`): each screen checks that it
 * does not display them.
 *
 * The mock state lives in the page: after a gesture that changes it, we navigate back through the application
 * (link, button), never with `page.goto`, which reloads and restores the seed.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const PROJECT = `/${TENANT}/projects/prj_conso`;
const NAV = 'Navigation principale';
/** Every secret value in the seed is "dummy-value-…"; `enc:v1:` is the sealed form. */
const LEAK = /dummy-value|enc:v1:|\*{6,}/u;

function watchConsole(page: Page) {
  const errors: string[] = [];
  const resources: string[] = [];
  page.on('console', (message) => {
    if (message.type() !== 'error') return;
    if (message.text().startsWith('Failed to load resource')) resources.push(message.text());
    else errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return { errors, resources };
}

async function shoot(page: Page, name: string) {
  // The pointer stays where the last click left it (a closed list option, for example):
  // depending on timing, hovering a border shows there or not. Empty corner of the page: captures
  // identical from one run to the next.
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled' });
}

/** Sign-in (mock mode local provider), then the target page (query opened AFTER signing in). */
async function signIn(page: Page, target: string) {
  const [path, query] = target.split('?', 2);
  await page.goto(`/login?returnTo=${encodeURIComponent(path!)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
  if (query) {
    await page.goto(target);
    await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
  }
}

/** A route that validates `?tab=` rewrites the URL with its query: we wait for the PATH. */
const atPath = (page: Page, path: string | RegExp) =>
  page.waitForURL((url) => (typeof path === 'string' ? url.pathname === path : path.test(url.pathname)));

async function choose(page: Page, field: string, option: string | RegExp) {
  await page.locator(`#field-${field}`).click();
  await page.getByRole('option', { name: option }).click();
}

const noLeak = async (page: Page) => expect(await page.locator('body').innerText()).not.toMatch(LEAK);

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('navigation', () => {
  test('Members, Tokens and agents, Secrets and Libraries are routed links — no more inert entry from the lot', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, PROJECT);
    const nav = page.getByRole('navigation', { name: NAV });
    for (const [label, href] of [
      ['Membres', `/${TENANT}/members`],
      ['Jetons et agents', `/${TENANT}/tokens`],
      ['Secrets', `/${TENANT}/secrets`],
      ['Librairies', `/${TENANT}/libraries`],
    ] as const)
      // `exact`: "Secrets" would also match "Secret store" (ADR 0095), which only appears once the
      // `/tenant/admin` permission is checked — hence a failure depending on timing (graal-console-r6jqb, 2026-11-09).
      await expect(nav.getByRole('link', { name: label, exact: true })).toHaveAttribute('href', href);
    // The only entries still inert are not part of this lot (activity, workspaces, usage).
    await expect(nav.getByRole('button', { name: 'Membres' })).toHaveCount(0);
    await expect(nav.getByRole('button', { name: 'Jetons et agents' })).toHaveCount(0);

    await nav.getByRole('link', { name: 'Jetons et agents' }).click();
    await atPath(page, `/${TENANT}/tokens`);
    await expect(page.getByTestId('tokens-list')).toBeVisible();
    // ⌘K palette: the same targets.
    await page.keyboard.press('Control+k');
    await expect(page.getByRole('dialog').getByTestId('palette-nav-secrets')).toHaveText('Secrets');
    await page.getByRole('dialog').getByTestId('palette-nav-libraries').click();
    await atPath(page, `/${TENANT}/libraries`);
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('tokens and agents', () => {
  test('list: agent tokens and API tokens, no secret', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/tokens`);
    const list = page.getByTestId('tokens-list');
    await expect(list.getByRole('row', { name: /agent-mcp/u })).toContainText('Agent');
    const personal = list.getByRole('row', { name: /camille-workstation/u });
    await expect(personal).toContainText('API personnel');
    // Its own roles are counted, like those of an agent: it never borrows its creator's.
    await expect(personal.getByRole('cell').nth(3)).toHaveText('0');
    await noLeak(page);
    await shoot(page, 'l4-tokens');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('create an agent token: bounded to a project, secret shown ONCE, then `claude mcp add`', async ({
    page,
    context,
  }) => {
    await context.grantPermissions(['clipboard-read', 'clipboard-write']);
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/tokens`);
    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `/${TENANT}/tokens/new`);

    // Kind: agent by default, the explanation says so.
    await expect(page.getByTestId('token-kind-help-agent')).toBeVisible();
    await page.getByTestId('token-wizard-next').click();
    // Identity: the name is required.
    await page.getByTestId('token-wizard-next').click();
    await expect(page.locator('#field-name-error')).toBeVisible();
    await page.locator('#field-name').fill('agent-previsions');
    await page.locator('#field-description').fill('Agent Claude de l’acte 7 : prévisions seulement.');
    await page.getByTestId('token-wizard-next').click();
    // Permissions: project and role required for an agent.
    await page.getByTestId('token-wizard-next').click();
    await expect(page.locator('#field-projectId-error')).toBeVisible();
    await choose(page, 'projectId', 'conso-energie');
    await choose(page, 'roleId', 'Project Contributor');
    await shoot(page, 'l4-token-new-rights');
    await page.getByTestId('token-wizard-next').click();
    await expect(page.getByTestId('token-review')).toContainText('conso-energie');
    await page.getByTestId('token-wizard-finish').click();

    // L'display unique.
    const reveal = page.getByTestId('token-reveal');
    await expect(reveal).toBeVisible();
    const secret = (await page.getByTestId('token-secret').innerText()).trim();
    expect(secret).toMatch(/^dummy-value-/u);
    await expect(page.getByTestId('token-grant-status')).toHaveAttribute('data-status', 'granted');
    const clientId = (await page.getByTestId('token-client-id').innerText()).trim();
    expect(clientId).toMatch(/^idn_agent_previsions_/u);
    // The snippets: the created client, the tenant's realm, the MCP server — never the secret.
    const command = await page.getByTestId('token-command').innerText();
    expect(command).toContain('read -rs GRAAL_AGENT_CLIENT_SECRET');
    expect(command).toContain(`--data-urlencode client_id=${clientId}`);
    expect(command).toContain('--data-urlencode "client_secret@-"');
    expect(command).toContain('/realms/energie-demo/protocol/openid-connect/token');
    expect(command).not.toContain(secret);
    const mcpAdd = await page.getByTestId('token-mcp-add').innerText();
    expect(mcpAdd).toContain('claude mcp add --transport http graal http://localhost:8787/mcp');
    // Single quotes: Claude Code's configuration keeps the variable, not the expiring token.
    expect(mcpAdd).toContain("--header 'Authorization: Bearer ${GRAAL_AGENT_TOKEN}'");
    expect(mcpAdd).not.toContain(secret);
    await page.getByTestId('token-secret-copy').click();
    expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(secret);
    await shoot(page, 'l4-token-created');

    // Once left, the secret is nowhere anymore.
    await page.getByTestId('token-reveal-done').click();
    await atPath(page, `/${TENANT}/tokens/agents/${clientId}`);
    await expect(page.getByTestId('token-summary')).toContainText(clientId);
    await expect(page.getByTestId('token-secret-sealed')).toHaveText('Jamais réaffiché');
    await expect(page.getByTestId('token-mcp-add')).toBeVisible();
    expect(await page.locator('body').innerText()).not.toContain(secret);
    await noLeak(page);
    await shoot(page, 'l4-token-detail');

    // Their permissions: the role granted at creation, revocable.
    await page.getByTestId('tab-rights').click();
    await expect(
      page.getByTestId('token-rights').getByRole('row', { name: /Project Contributor/u }),
    ).toBeVisible();
    await shoot(page, 'l4-token-rights');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('personal API token: its own rights only, with a Permissions tab', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/tokens/api/app_desk_camille`);
    await expect(page.getByTestId('token-summary')).toContainText('Camille Martin');
    await expect(page.getByTestId('token-detail')).toContainText('Il n’hérite pas des vôtres');
    await expect(page.getByTestId('tab-rights')).toBeVisible();
    await noLeak(page);
    await shoot(page, 'l4-token-api');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('delete an agent token: confirmation, then back to the list', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/tokens/agents/idn_agent_mcp`);
    await page.getByTestId('token-delete').click();
    await expect(page.getByTestId('token-delete-dialog')).toContainText('agent-mcp');
    await page.getByTestId('token-delete-dialog-confirm').click();
    await atPath(page, `/${TENANT}/tokens`);
    await expect(page.getByTestId('tokens-list').getByRole('row', { name: /agent-mcp/u })).toHaveCount(0);
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('secrets', () => {
  test('list, masked creation, summary without value, replacement, access', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/secrets`);
    // Six: those of the pg-conso and sftp-meteo connections (lot L07), then that of the Entra OAuth connection (#655).
    await expect(page.getByTestId('secrets-list-range')).toContainText('sur 6');
    await noLeak(page);
    await shoot(page, 'l4-secrets');

    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `/${TENANT}/secrets/new`);
    await expect(page.locator('#field-value')).toHaveAttribute('type', 'password');
    await page.locator('#field-name').fill('API METEO');
    await page.locator('#field-value').fill('dummy-value-saisie');
    await page.getByTestId('secret-form-submit').click();
    await expect(page.locator('#field-name-error')).toBeVisible();
    await page.locator('#field-name').fill('API_METEO_KEY');
    await page.locator('#field-description').fill('Clé de l’API Météo-France.');
    await shoot(page, 'l4-secret-new');
    await page.getByTestId('secret-form-submit').click();

    await atPath(page, `/${TENANT}/secrets/sec_api_meteo_key`);
    await expect(page.getByTestId('secret-summary')).toContainText('API_METEO_KEY');
    await expect(page.getByTestId('secret-sealed')).toContainText('jamais réaffichée');
    await noLeak(page);
    await shoot(page, 'l4-secret-summary');

    await page.getByTestId('tab-value').click();
    await expect(page.locator('#field-value')).toHaveValue('');
    await expect(page.locator('#field-value')).toHaveAttribute('type', 'password');
    await page.locator('#field-value').fill('dummy-value-remplacee');
    await page.getByTestId('secret-rotate-submit').click();
    await expect(page.getByText('Valeur du secret « API_METEO_KEY » remplacée.')).toBeVisible();
    await expect(page.locator('#field-value')).toHaveValue('');
    await noLeak(page);
    await shoot(page, 'l4-secret-value');

    await page.getByTestId('tab-access').click();
    await expect(page.getByTestId('resource-state-empty')).toBeVisible();
    await page.getByTestId('secret-grant-open').click();
    await choose(page, 'principalType', 'Un groupe');
    await choose(page, 'principalGroup', 'data-team');
    await choose(page, 'roleId', 'Project Reader');
    await page.getByTestId('grant-form-submit').click();
    await expect(page.getByTestId('secret-access').getByRole('row', { name: /data-team/u })).toBeVisible();
    await shoot(page, 'l4-secret-access');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('managed bucket secret', () => {
  test('the value of a managed bucket key cannot be replaced: explanation, no form', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/secrets/sec_models_key`);
    await page.getByTestId('tab-value').click();
    await expect(page.getByTestId('secret-rotate-managed')).toContainText('bucket géré « models »');
    await expect(page.getByTestId('secret-rotate-submit')).toHaveCount(0);
    await shoot(page, 'l4-secret-bucket-managed');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('libraries', () => {
  test('list, upload, download, deletion', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/libraries`);
    const list = page.getByTestId('libraries-list');
    await expect(page.getByTestId('libraries-list-range')).toContainText('2');
    await expect(list.getByText('conso_tools-0.3.0-py3-none-any.whl')).toBeVisible();

    const chooser = page.waitForEvent('filechooser');
    await page.getByTestId('library-upload').click();
    await (
      await chooser
    ).setFiles({
      name: 'meteo_tools-1.0.0-py3-none-any.whl',
      mimeType: 'application/zip',
      buffer: Buffer.from('PK'),
    });
    await expect(page.getByText('1 fichier déposé.')).toBeVisible();
    await expect(list.getByText('meteo_tools-1.0.0-py3-none-any.whl')).toBeVisible();
    await shoot(page, 'l4-libraries');

    const download = page.waitForEvent('download');
    await list
      .getByRole('row', { name: /requirements\.txt/u })
      .getByTestId('library-download')
      .click();
    expect((await download).suggestedFilename()).toBe('requirements.txt');

    await list
      .getByRole('row', { name: /requirements\.txt/u })
      .getByTestId('library-delete')
      .click();
    await expect(page.getByTestId('library-delete-dialog')).toContainText('requirements.txt');
    await shoot(page, 'l4-library-deletion');
    await page.getByTestId('library-delete-dialog-confirm').click();
    await expect(list.getByText('requirements.txt')).toHaveCount(0);
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('members, groups, identity providers', () => {
  test('organization members: list, creation (masked password), detail, permissions, activity', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/members`);
    // 4 since ADR 0121: Inès Moreau, provisioned by SCIM.
    await expect(page.getByTestId('members-list-range')).toContainText('4');
    await expect(
      page.getByTestId('members-list').getByRole('row', { name: /Camille Martin/u }),
    ).toContainText('Verrouillé');
    await noLeak(page);
    await shoot(page, 'l4-members');

    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `/${TENANT}/members/new`);
    await expect(page.locator('#field-password')).toHaveAttribute('type', 'password');
    await expect(page.locator('#field-confirm')).toHaveAttribute('type', 'password');
    await page.locator('#field-username').fill('lea.martin');
    await page.locator('#field-firstname').fill('Léa');
    await page.locator('#field-lastname').fill('Martin');
    await page.locator('#field-email').fill('lea.martin@energie-demo.fr');
    await page.locator('#field-password').fill('password-initial');
    await page.locator('#field-confirm').fill('password-other');
    await page.getByTestId('member-form-submit').click();
    await expect(page.locator('#field-confirm-error')).toContainText('diffèrent');
    await page.locator('#field-confirm').fill('password-initial');
    await shoot(page, 'l4-member-new');
    await page.getByTestId('member-form-submit').click();
    await atPath(page, `/${TENANT}/members/usr_lea_martin`);
    await expect(page.getByTestId('member-summary')).toContainText('lea.martin');
    expect(await page.locator('body').innerText()).not.toContain('password-initial');
    await noLeak(page);

    // Camille's detail: their roles (revocable) and their sign-ins.
    await page.getByRole('link', { name: 'Retour' }).click();
    await atPath(page, `/${TENANT}/members`);
    await page.getByRole('link', { name: 'Camille Martin' }).click();
    await atPath(page, `/${TENANT}/members/usr_camille`);
    await expect(page.getByTestId('member-delete')).toHaveCount(0);
    await shoot(page, 'l4-member-detail');
    await page.getByTestId('tab-rights').click();
    await expect(
      page.getByTestId('member-rights').getByRole('row', { name: /Tenant Administrator/u }),
    ).toBeVisible();
    await shoot(page, 'l4-member-rights');
    await page.getByTestId('tab-activity').click();
    await expect(page.getByTestId('member-activity')).toContainText('Nantes');
    await noLeak(page);
    await shoot(page, 'l4-member-activity');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('groups: list, creation, detail (membership is not in the contract, which is said)', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/members`);
    await page.getByTestId('members-groups-link').click();
    await atPath(page, `/${TENANT}/groups`);
    // 3 since ADR 0121: "Energy Analysts", set up by SCIM.
    await expect(page.getByTestId('groups-list-range')).toContainText('3');
    await shoot(page, 'l4-groups');
    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `/${TENANT}/groups/new`);
    await page.locator('#field-name').fill('analystes');
    await page.locator('#field-description').fill('Read-only on the energy projects.');
    await shoot(page, 'l4-group-new');
    await page.getByTestId('group-form-submit').click();
    await atPath(page, `/${TENANT}/groups/grp_analystes`);
    await expect(page.getByTestId('group-summary')).toContainText('analystes');
    await expect(page.getByTestId('group-members-note')).toBeVisible();
    await shoot(page, 'l4-group-detail');
    await page.getByTestId('tab-rights').click();
    await expect(page.getByTestId('resource-state-empty')).toBeVisible();
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('identity providers: list, creation (masked client secret), redirect URI', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/members`);
    await page.getByTestId('members-idp-link').click();
    await atPath(page, `/${TENANT}/identity-providers`);
    await expect(page.getByTestId('identity-providers-list')).toContainText('Microsoft Entra ID');
    await noLeak(page);
    await shoot(page, 'l4-suppliers');

    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `/${TENANT}/identity-providers/new`);
    await expect(page.locator('#field-clientSecret')).toHaveAttribute('type', 'password');
    await page.locator('#field-name').fill('Google — energie-demo');
    await choose(page, 'type', 'Google');
    await page.locator('#field-clientId').fill('client-google-energie-demo');
    await page.locator('#field-clientSecret').fill('dummy-value-google');
    await shoot(page, 'l4-supplier-new');
    await page.getByTestId('identity-provider-form-submit').click();
    await atPath(page, /^\/energie-demo\/identity-providers\/idp_google/u);
    await expect(page.getByTestId('identity-provider-summary')).toContainText('client-google-energie-demo');
    await expect(page.getByTestId('identity-provider-secret')).toHaveText('Jamais réaffiché');
    await expect(page.getByTestId('identity-provider-redirect')).toContainText(
      '/realms/energie-demo/broker/idp_google_energie_demo/endpoint',
    );
    await noLeak(page);
    await shoot(page, 'l4-supplier-detail');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('identity federation (F8.8) and white label (F9.11)', () => {
  test('SAML: type-specific section, configuration in the detail; LDAP refused by the directory; AD editable', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/identity-providers/new`);
    await page.locator('#field-name').fill('SAML Prefecture');
    await choose(page, 'type', 'SAML 2.0');
    // SAML section: neither client id nor client secret; metadata OR SSO + entity.
    await expect(page.locator('#field-clientId')).toHaveCount(0);
    await expect(page.locator('#field-metadataUrl')).toBeVisible();
    await page.locator('#field-ssoUrl').fill('https://idp.prefecture.test/saml/sso');
    await page.locator('#field-entityId').fill('https://idp.prefecture.test/saml');
    await page.locator('#field-signingCertificate').fill('MIIC-dummy-signature-certificate');
    await choose(page, 'principalType', /^Attribut$/u);
    await page.locator('#field-principalAttribute').fill('uid');
    await shoot(page, 'l9-supplier-saml-new');
    await page.getByTestId('identity-provider-form-submit').click();
    await atPath(page, `/${TENANT}/identity-providers/idp_saml_prefecture`);
    const configuration = page.getByTestId('identity-provider-configuration');
    await expect(configuration.locator('[data-metadata-key="sso_url"]')).toHaveText(
      'https://idp.prefecture.test/saml/sso',
    );
    await expect(configuration.locator('[data-metadata-key="principal_attribute"]')).toHaveText('uid');
    await expect(configuration).toContainText('Certificat de signature');
    await noLeak(page);
    await shoot(page, 'l9-supplier-saml-detail');

    // LDAP: connection URL, users DN, bind DN and password (masked).
    await page.goto(`/${TENANT}/identity-providers/new`);
    await page.locator('#field-name').fill('Unreachable directory');
    await choose(page, 'type', 'Annuaire LDAP');
    await expect(page.locator('#field-bindCredential')).toHaveAttribute('type', 'password');
    await page.locator('#field-connectionUrl').fill('ldaps://ldap.unreachable.invalid:636');
    await page.locator('#field-usersDn').fill('ou=people,dc=unreachable,dc=invalid');
    await page.locator('#field-bindDn').fill('cn=graal,dc=unreachable,dc=invalid');
    await page.locator('#field-bindCredential').fill('dummy-value-binding');
    await page.getByTestId('identity-provider-form-submit').click();
    // 400 IDENTITY_PROVIDER_INVALID: the backend message NAMES the problem.
    await expect(page.getByTestId('identity-provider-form-error')).toContainText('refused the bind');
    await shoot(page, 'l9-supplier-ldap-refuse');

    // The seed's Active Directory: configuration read, bind password never shown again.
    await page.goto(`/${TENANT}/identity-providers/idp_directory_ad`);
    await expect(page.getByTestId('identity-provider-summary')).toContainText('DN de liaison');
    await expect(page.getByTestId('identity-provider-secret')).toHaveText('Jamais réaffiché');
    await expect(
      page.getByTestId('identity-provider-configuration').locator('[data-metadata-key="connection_url"]'),
    ).toHaveText('ldaps://ad.corp.energie-demo.test:636');
    await expect(page.getByTestId('identity-provider-redirect')).toHaveCount(0);
    await noLeak(page);
    await shoot(page, 'l9-supplier-ad-detail');
    await page.getByTestId('tab-definition').click();
    await expect(page.locator('#field-type')).toHaveCount(0);
    await choose(page, 'searchScope', 'Un seul niveau');
    await page.getByTestId('identity-provider-definition-submit').click();
    await expect(page.getByText('Modifications enregistrées.')).toBeVisible();
    expect(errors).toEqual([]);
    expect(resources.filter((line) => !/status of 400/u.test(line))).toEqual([]);
  });

  test('white label: name, logo, primary color applied to the console; explicit refusal', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/branding`);
    await expect(
      page.getByRole('navigation', { name: NAV }).getByRole('link', { name: 'Marque blanche' }),
    ).toHaveAttribute('href', `/${TENANT}/branding`);
    await shoot(page, 'l9-white-label-empty');
    // Before the form: saving the logo reloads the style, hence the form.
    // The logo is uploaded (PNG or SVG): served by the console, it passes the CSP `img-src 'self'`.
    await page.getByTestId('white-label-logo-input').setInputFiles({
      name: 'logo.svg',
      mimeType: 'image/svg+xml',
      buffer: Buffer.from(
        '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><circle cx="12" cy="12" r="10"/></svg>',
      ),
    });
    await expect(page.getByText('Logo enregistré.')).toBeVisible();
    await page.locator('#field-brandName').fill('Énergie Démo');
    // A TENANT color (entered data), not an interface color: `#` + digits.
    const teal = `#${'0F766E'}`;
    await page.locator('#field-primaryColor').fill(teal);
    await choose(page, 'loginTheme', 'graal');
    // F9.11: the custom domain, lowercased (the backend does the same).
    await page.locator('#field-customDomain').fill('Console.Energie-Demo.example');
    await page.getByTestId('white-label-form-submit').click();
    await expect(page.getByText('Marque blanche enregistrée.')).toBeVisible();
    // Applied to the console: name and logo in the sidebar, accent token overridden.
    await expect(page.getByTestId('brand-name')).toHaveText('Énergie Démo');
    await expect(page.getByTestId('brand-logo')).toHaveAttribute(
      'src',
      new RegExp(`^/api/v1/brand/${TENANT}/logo\\?v=[0-9a-f]{16}$`, 'u'),
    );
    await expect
      .poll(() => page.evaluate(() => document.documentElement.style.getPropertyValue('--g-primary')))
      .toBe(teal);
    // And rendered: the primary button carries the tenant's fill color, not only the token on `<html>`.
    const rendered = await page.evaluate((color) => {
      const probe = document.body.appendChild(document.createElement('i'));
      probe.style.color = color;
      const computed = getComputedStyle(probe).color;
      probe.remove();
      return computed;
    }, teal);
    // The mouse leaves the button: on hover, the fill is softened.
    await page.mouse.move(0, 0);
    await expect(page.getByTestId('white-label-form-submit')).toHaveCSS('background-color', rendered);
    await expect(page.getByTestId('white-label-swatch')).toBeVisible();
    await expect(page.locator('#field-customDomain')).toHaveValue('console.energie-demo.example');
    await shoot(page, 'l9-white-label');

    // A malformed color is refused before the network (same rule as the backend).
    await page.locator('#field-primaryColor').fill('teal');
    await page.getByTestId('white-label-form-submit').click();
    await expect(page.locator('#field-primaryColor')).toHaveAttribute('aria-invalid', 'true');
    await page.locator('#field-primaryColor').fill(teal);
    // A domain with a scheme is refused before the network.
    await page.locator('#field-customDomain').fill('https://console.energie-demo.example');
    await page.getByTestId('white-label-form-submit').click();
    await expect(page.locator('#field-customDomain')).toHaveAttribute('aria-invalid', 'true');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('two-factor authentication (F8.8): policy read back, imposed on administrators, then lifted', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/mfa`);
    await expect(
      page.getByRole('navigation', { name: NAV }).getByRole('link', { name: 'Double facteur' }),
    ).toHaveAttribute('href', `/${TENANT}/mfa`);
    await expect(page.getByTestId('mfa-current-policy')).toHaveText('Aucun second facteur n’est imposé.');
    await choose(page, 'policy', 'Obligatoire pour les administrateurs');
    await choose(page, 'method', /TOTP/u);
    await page.getByTestId('mfa-form-submit').click();
    await expect(page.getByText('Politique de double facteur appliquée au realm.')).toBeVisible();
    await expect(page.getByTestId('mfa-current-policy')).toContainText('imposé aux administrateurs');
    await expect(page.getByTestId('mfa-administrators')).toContainText('2 comptes administrateurs');
    await shoot(page, 'l9-double-factor');
    await choose(page, 'policy', 'Non imposé');
    await page.getByTestId('mfa-form-submit').click();
    await expect(page.getByTestId('mfa-current-policy')).toHaveText('Aucun second facteur n’est imposé.');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('members of a project', () => {
  test('from the overview: who has access, add a member, revoke', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, PROJECT);
    await page.getByTestId('overview-members').click();
    await atPath(page, `${PROJECT}/members`);
    const members = page.getByTestId('project-members');
    await expect(members.getByRole('row', { name: /agent-mcp/u })).toContainText('Project Contributor');
    await expect(members.getByRole('row', { name: /Yanis Benali/u })).toContainText('Project Reader');
    await noLeak(page);
    await shoot(page, 'l4-project-members');

    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `${PROJECT}/members/new`);
    await choose(page, 'principalUser', 'Claire Dupont');
    await choose(page, 'roleId', 'Project Contributor');
    await shoot(page, 'l4-project-member-addition');
    await page.getByTestId('project-member-form-submit').click();
    await atPath(page, `${PROJECT}/members`);
    await expect(members.getByRole('row', { name: /Claire Dupont/u })).toContainText('Project Contributor');

    await members
      .getByRole('row', { name: /Yanis Benali/u })
      .getByRole('button', { name: 'Révoquer' })
      .click();
    await page.getByTestId('revoke-dialog-confirm').click();
    await expect(members.getByRole('row', { name: /Yanis Benali/u })).toHaveCount(0);
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});
