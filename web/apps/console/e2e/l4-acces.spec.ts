// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes du lot **console L4 — Accès et gouvernance** (revue du 27/09 : §4 C11 côté front, C15, C20,
 * §1 « Console ») : jetons d'agent et API (création avec affichage UNIQUE du secret, puis l'extrait
 * `claude mcp add`), secrets (jamais réaffichés), librairies, membres d'un projet, utilisateurs,
 * groupes, fournisseurs d'identité.
 *
 * Definition of done du dépôt : chaque route se rend **sans une seule erreur de console**, et laisse
 * une capture `l4-*.png` dans `docs/design/routes/`. Tout passe par MSW, dont les réponses portent
 * les valeurs secrètes que rend le backend (`src/mocks/access-db.ts`) : chaque écran vérifie qu'il
 * ne les affiche pas.
 *
 * L'état du mock vit dans la page : après un geste qui le modifie, on revient par l'application
 * (lien, bouton), jamais par `page.goto`, qui recharge et remet la graine.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const PROJECT = `/${TENANT}/projects/prj_conso`;
const NAV = 'Navigation principale';
/** Toute valeur secrète de la graine est « valeur-factice-… » ; `enc:v1:` est la forme scellée. */
const LEAK = /valeur-factice|enc:v1:|\*{6,}/u;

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
  // Le pointeur reste là où le dernier clic l'a laissé (une option de liste refermée, par exemple) :
  // selon le moment, le survol d'une bordure s'y dessine ou non. Coin vide de la page : captures
  // identiques d'une exécution à l'autre.
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled' });
}

/** Connexion (fournisseur local du mode mock), puis la page visée (query ouverte APRÈS la connexion). */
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

/** Une route qui valide `?tab=` réécrit l'URL avec sa query : on attend le CHEMIN. */
const atPath = (page: Page, path: string | RegExp) =>
  page.waitForURL((url) => (typeof path === 'string' ? url.pathname === path : path.test(url.pathname)));

async function choose(page: Page, field: string, option: string | RegExp) {
  await page.locator(`#field-${field}`).click();
  await page.getByRole('option', { name: option }).click();
}

const noLeak = async (page: Page) => expect(await page.locator('body').innerText()).not.toMatch(LEAK);

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('navigation', () => {
  test('Membres, Jetons et agents, Secrets et Librairies sont des liens routés — plus aucune entrée inerte du lot', async ({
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
      // `exact` : « Secrets » prendrait aussi « Coffre des secrets » (ADR 0095), qui n'apparaît qu'une fois le droit
      // `/tenant/admin` vérifié — d'où un rouge selon l'instant (graal-console-r6jqb, 2026-11-09).
      await expect(nav.getByRole('link', { name: label, exact: true })).toHaveAttribute('href', href);
    // Les seules entrées encore inertes ne sont pas de ce lot (activité, espaces de travail, usage).
    await expect(nav.getByRole('button', { name: 'Membres' })).toHaveCount(0);
    await expect(nav.getByRole('button', { name: 'Jetons et agents' })).toHaveCount(0);

    await nav.getByRole('link', { name: 'Jetons et agents' }).click();
    await atPath(page, `/${TENANT}/tokens`);
    await expect(page.getByTestId('tokens-list')).toBeVisible();
    // Palette ⌘K : les mêmes cibles.
    await page.keyboard.press('Control+k');
    await expect(page.getByRole('dialog').getByTestId('palette-nav-secrets')).toHaveText('Secrets');
    await page.getByRole('dialog').getByTestId('palette-nav-libraries').click();
    await atPath(page, `/${TENANT}/libraries`);
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('jetons et agents', () => {
  test('liste : jetons d’agent et jetons API, aucun secret', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/tokens`);
    const list = page.getByTestId('tokens-list');
    await expect(list.getByRole('row', { name: /agent-mcp/u })).toContainText('Agent');
    await expect(list.getByRole('row', { name: /poste-camille/u })).toContainText('API personnel');
    await expect(list.getByRole('row', { name: /poste-camille/u })).toContainText('vos droits');
    await noLeak(page);
    await shoot(page, 'l4-jetons');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('créer un jeton d’agent : borné à un projet, secret affiché UNE fois, puis `claude mcp add`', async ({
    page,
    context,
  }) => {
    await context.grantPermissions(['clipboard-read', 'clipboard-write']);
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/tokens`);
    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `/${TENANT}/tokens/new`);

    // Sorte : agent par défaut, l'explication le dit.
    await expect(page.getByTestId('token-kind-help-agent')).toBeVisible();
    await page.getByTestId('token-wizard-next').click();
    // Identité : le nom est exigé.
    await page.getByTestId('token-wizard-next').click();
    await expect(page.locator('#field-name-error')).toBeVisible();
    await page.locator('#field-name').fill('agent-previsions');
    await page.locator('#field-description').fill('Agent Claude de l’acte 7 : prévisions seulement.');
    await page.getByTestId('token-wizard-next').click();
    // Droits : projet et rôle exigés pour un agent.
    await page.getByTestId('token-wizard-next').click();
    await expect(page.locator('#field-projectId-error')).toBeVisible();
    await choose(page, 'projectId', 'conso-energie');
    await choose(page, 'roleId', 'Project Contributor');
    await shoot(page, 'l4-jeton-nouveau-droits');
    await page.getByTestId('token-wizard-next').click();
    await expect(page.getByTestId('token-review')).toContainText('conso-energie');
    await page.getByTestId('token-wizard-finish').click();

    // L'affichage unique.
    const reveal = page.getByTestId('token-reveal');
    await expect(reveal).toBeVisible();
    const secret = (await page.getByTestId('token-secret').innerText()).trim();
    expect(secret).toMatch(/^valeur-factice-/u);
    await expect(page.getByTestId('token-grant-status')).toHaveAttribute('data-status', 'granted');
    const clientId = (await page.getByTestId('token-client-id').innerText()).trim();
    expect(clientId).toMatch(/^idn_agent_previsions_/u);
    // Les extraits : le client créé, le realm du tenant, le serveur MCP — jamais le secret.
    const command = await page.getByTestId('token-command').innerText();
    expect(command).toContain('read -rs GRAAL_AGENT_CLIENT_SECRET');
    expect(command).toContain(`--data-urlencode client_id=${clientId}`);
    expect(command).toContain('--data-urlencode "client_secret@-"');
    expect(command).toContain('/realms/energie-demo/protocol/openid-connect/token');
    expect(command).not.toContain(secret);
    const mcpAdd = await page.getByTestId('token-mcp-add').innerText();
    expect(mcpAdd).toContain('claude mcp add --transport http graal http://localhost:8787/mcp');
    // Guillemets simples : la configuration de Claude Code garde la variable, pas le jeton qui expire.
    expect(mcpAdd).toContain("--header 'Authorization: Bearer ${GRAAL_AGENT_TOKEN}'");
    expect(mcpAdd).not.toContain(secret);
    await page.getByTestId('token-secret-copy').click();
    expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(secret);
    await shoot(page, 'l4-jeton-cree');

    // Une fois quitté, le secret n'est plus nulle part.
    await page.getByTestId('token-reveal-done').click();
    await atPath(page, `/${TENANT}/tokens/agents/${clientId}`);
    await expect(page.getByTestId('token-summary')).toContainText(clientId);
    await expect(page.getByTestId('token-secret-sealed')).toHaveText('Jamais réaffiché');
    await expect(page.getByTestId('token-mcp-add')).toBeVisible();
    expect(await page.locator('body').innerText()).not.toContain(secret);
    await noLeak(page);
    await shoot(page, 'l4-jeton-detail');

    // Ses droits : le rôle accordé à la création, révocable.
    await page.getByTestId('tab-rights').click();
    await expect(
      page.getByTestId('token-rights').getByRole('row', { name: /Project Contributor/u }),
    ).toBeVisible();
    await shoot(page, 'l4-jeton-droits');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('jeton API personnel : agit avec les droits de son créateur, pas d’onglet Droits', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/tokens/api/app_poste_camille`);
    await expect(page.getByTestId('token-summary')).toContainText('Camille Martin');
    await expect(page.getByTestId('tab-rights')).toHaveCount(0);
    await expect(page.getByTestId('token-detail')).toContainText('il agit avec vos propres droits');
    await noLeak(page);
    await shoot(page, 'l4-jeton-api');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('supprimer un jeton d’agent : confirmation, puis retour à la liste', async ({ page }) => {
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
  test('liste, création masquée, résumé sans valeur, remplacement, accès', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/secrets`);
    // Six : ceux des connexions pg-conso et sftp-meteo (lot L07), puis celui de la connexion OAuth Entra (#655).
    await expect(page.getByTestId('secrets-list-range')).toContainText('sur 6');
    await noLeak(page);
    await shoot(page, 'l4-secrets');

    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `/${TENANT}/secrets/new`);
    await expect(page.locator('#field-value')).toHaveAttribute('type', 'password');
    await page.locator('#field-name').fill('API METEO');
    await page.locator('#field-value').fill('valeur-factice-saisie');
    await page.getByTestId('secret-form-submit').click();
    await expect(page.locator('#field-name-error')).toBeVisible();
    await page.locator('#field-name').fill('API_METEO_KEY');
    await page.locator('#field-description').fill('Clé de l’API Météo-France.');
    await shoot(page, 'l4-secret-nouveau');
    await page.getByTestId('secret-form-submit').click();

    await atPath(page, `/${TENANT}/secrets/sec_api_meteo_key`);
    await expect(page.getByTestId('secret-summary')).toContainText('API_METEO_KEY');
    await expect(page.getByTestId('secret-sealed')).toContainText('jamais réaffichée');
    await noLeak(page);
    await shoot(page, 'l4-secret-resume');

    await page.getByTestId('tab-value').click();
    await expect(page.locator('#field-value')).toHaveValue('');
    await expect(page.locator('#field-value')).toHaveAttribute('type', 'password');
    await page.locator('#field-value').fill('valeur-factice-remplacee');
    await page.getByTestId('secret-rotate-submit').click();
    await expect(page.getByText('Valeur du secret « API_METEO_KEY » remplacée.')).toBeVisible();
    await expect(page.locator('#field-value')).toHaveValue('');
    await noLeak(page);
    await shoot(page, 'l4-secret-valeur');

    await page.getByTestId('tab-access').click();
    await expect(page.getByTestId('resource-state-empty')).toBeVisible();
    await page.getByTestId('secret-grant-open').click();
    await choose(page, 'principalType', 'Un groupe');
    await choose(page, 'principalGroup', 'data-team');
    await choose(page, 'roleId', 'Project Reader');
    await page.getByTestId('grant-form-submit').click();
    await expect(page.getByTestId('secret-access').getByRole('row', { name: /data-team/u })).toBeVisible();
    await shoot(page, 'l4-secret-acces');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('secret de bucket géré', () => {
  test('la valeur d’une clé de bucket géré ne se remplace pas : explication, pas de formulaire', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/secrets/sec_modeles_cle`);
    await page.getByTestId('tab-value').click();
    await expect(page.getByTestId('secret-rotate-managed')).toContainText('bucket géré « modeles »');
    await expect(page.getByTestId('secret-rotate-submit')).toHaveCount(0);
    await shoot(page, 'l4-secret-bucket-gere');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('librairies', () => {
  test('liste, dépôt, téléchargement, suppression', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/libraries`);
    const list = page.getByTestId('libraries-list');
    await expect(page.getByTestId('libraries-list-range')).toContainText('2');
    await expect(list.getByText('conso_outils-0.3.0-py3-none-any.whl')).toBeVisible();

    const chooser = page.waitForEvent('filechooser');
    await page.getByTestId('library-upload').click();
    await (
      await chooser
    ).setFiles({
      name: 'meteo_outils-1.0.0-py3-none-any.whl',
      mimeType: 'application/zip',
      buffer: Buffer.from('PK'),
    });
    await expect(page.getByText('1 fichier déposé.')).toBeVisible();
    await expect(list.getByText('meteo_outils-1.0.0-py3-none-any.whl')).toBeVisible();
    await shoot(page, 'l4-librairies');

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
    await shoot(page, 'l4-librairie-suppression');
    await page.getByTestId('library-delete-dialog-confirm').click();
    await expect(list.getByText('requirements.txt')).toHaveCount(0);
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('membres, groupes, fournisseurs d’identité', () => {
  test('membres de l’organisation : liste, création (mot de passe masqué), détail, droits, activité', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/members`);
    // 4 depuis l'ADR 0121 : Inès Moreau, provisionnée par SCIM.
    await expect(page.getByTestId('members-list-range')).toContainText('4');
    await expect(
      page.getByTestId('members-list').getByRole('row', { name: /Camille Martin/u }),
    ).toContainText('Verrouillé');
    await noLeak(page);
    await shoot(page, 'l4-membres');

    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `/${TENANT}/members/new`);
    await expect(page.locator('#field-password')).toHaveAttribute('type', 'password');
    await expect(page.locator('#field-confirm')).toHaveAttribute('type', 'password');
    await page.locator('#field-username').fill('lea.martin');
    await page.locator('#field-firstname').fill('Léa');
    await page.locator('#field-lastname').fill('Martin');
    await page.locator('#field-email').fill('lea.martin@energie-demo.fr');
    await page.locator('#field-password').fill('mot-de-passe-initial');
    await page.locator('#field-confirm').fill('mot-de-passe-autre');
    await page.getByTestId('member-form-submit').click();
    await expect(page.locator('#field-confirm-error')).toContainText('diffèrent');
    await page.locator('#field-confirm').fill('mot-de-passe-initial');
    await shoot(page, 'l4-membre-nouveau');
    await page.getByTestId('member-form-submit').click();
    await atPath(page, `/${TENANT}/members/usr_lea_martin`);
    await expect(page.getByTestId('member-summary')).toContainText('lea.martin');
    expect(await page.locator('body').innerText()).not.toContain('mot-de-passe-initial');
    await noLeak(page);

    // Le détail de Camille : ses rôles (révocables) et ses connexions.
    await page.getByRole('link', { name: 'Retour' }).click();
    await atPath(page, `/${TENANT}/members`);
    await page.getByRole('link', { name: 'Camille Martin' }).click();
    await atPath(page, `/${TENANT}/members/usr_camille`);
    await expect(page.getByTestId('member-delete')).toHaveCount(0);
    await shoot(page, 'l4-membre-detail');
    await page.getByTestId('tab-rights').click();
    await expect(
      page.getByTestId('member-rights').getByRole('row', { name: /Tenant Administrator/u }),
    ).toBeVisible();
    await shoot(page, 'l4-membre-droits');
    await page.getByTestId('tab-activity').click();
    await expect(page.getByTestId('member-activity')).toContainText('Nantes');
    await noLeak(page);
    await shoot(page, 'l4-membre-activite');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('groupes : liste, création, détail (l’appartenance n’est pas au contrat, c’est dit)', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/members`);
    await page.getByTestId('members-groups-link').click();
    await atPath(page, `/${TENANT}/groups`);
    // 3 depuis l'ADR 0121 : « Analystes Énergie », posé par SCIM.
    await expect(page.getByTestId('groups-list-range')).toContainText('3');
    await shoot(page, 'l4-groupes');
    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `/${TENANT}/groups/new`);
    await page.locator('#field-name').fill('analystes');
    await page.locator('#field-description').fill('Lecture seule sur les projets énergie.');
    await shoot(page, 'l4-groupe-nouveau');
    await page.getByTestId('group-form-submit').click();
    await atPath(page, `/${TENANT}/groups/grp_analystes`);
    await expect(page.getByTestId('group-summary')).toContainText('analystes');
    await expect(page.getByTestId('group-members-note')).toBeVisible();
    await shoot(page, 'l4-groupe-detail');
    await page.getByTestId('tab-rights').click();
    await expect(page.getByTestId('resource-state-empty')).toBeVisible();
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('fournisseurs d’identité : liste, création (secret client masqué), URI de redirection', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/members`);
    await page.getByTestId('members-idp-link').click();
    await atPath(page, `/${TENANT}/identity-providers`);
    await expect(page.getByTestId('identity-providers-list')).toContainText('Microsoft Entra ID');
    await noLeak(page);
    await shoot(page, 'l4-fournisseurs');

    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `/${TENANT}/identity-providers/new`);
    await expect(page.locator('#field-clientSecret')).toHaveAttribute('type', 'password');
    await page.locator('#field-name').fill('Google — energie-demo');
    await choose(page, 'type', 'Google');
    await page.locator('#field-clientId').fill('client-google-energie-demo');
    await page.locator('#field-clientSecret').fill('valeur-factice-google');
    await shoot(page, 'l4-fournisseur-nouveau');
    await page.getByTestId('identity-provider-form-submit').click();
    await atPath(page, /^\/energie-demo\/identity-providers\/idp_google/u);
    await expect(page.getByTestId('identity-provider-summary')).toContainText('client-google-energie-demo');
    await expect(page.getByTestId('identity-provider-secret')).toHaveText('Jamais réaffiché');
    await expect(page.getByTestId('identity-provider-redirect')).toContainText(
      '/realms/energie-demo/broker/idp_google_energie_demo/endpoint',
    );
    await noLeak(page);
    await shoot(page, 'l4-fournisseur-detail');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('fédération d’identité (F8.8) et marque blanche (F9.11)', () => {
  test('SAML : section propre au type, configuration au détail ; LDAP refusé par l’annuaire ; AD éditable', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/identity-providers/new`);
    await page.locator('#field-name').fill('SAML Prefecture');
    await choose(page, 'type', 'SAML 2.0');
    // Section SAML : ni identifiant ni secret client ; métadonnées OU SSO + entité.
    await expect(page.locator('#field-clientId')).toHaveCount(0);
    await expect(page.locator('#field-metadataUrl')).toBeVisible();
    await page.locator('#field-ssoUrl').fill('https://idp.prefecture.test/saml/sso');
    await page.locator('#field-entityId').fill('https://idp.prefecture.test/saml');
    await page.locator('#field-signingCertificate').fill('MIIC-certificat-factice-de-signature');
    await choose(page, 'principalType', /^Attribut$/u);
    await page.locator('#field-principalAttribute').fill('uid');
    await shoot(page, 'l9-fournisseur-saml-nouveau');
    await page.getByTestId('identity-provider-form-submit').click();
    await atPath(page, `/${TENANT}/identity-providers/idp_saml_prefecture`);
    const configuration = page.getByTestId('identity-provider-configuration');
    await expect(configuration.locator('[data-metadata-key="sso_url"]')).toHaveText(
      'https://idp.prefecture.test/saml/sso',
    );
    await expect(configuration.locator('[data-metadata-key="principal_attribute"]')).toHaveText('uid');
    await expect(configuration).toContainText('Certificat de signature');
    await noLeak(page);
    await shoot(page, 'l9-fournisseur-saml-detail');

    // LDAP : URL de connexion, DN des utilisateurs, DN de liaison et mot de passe (masqué).
    await page.goto(`/${TENANT}/identity-providers/new`);
    await page.locator('#field-name').fill('Annuaire injoignable');
    await choose(page, 'type', 'Annuaire LDAP');
    await expect(page.locator('#field-bindCredential')).toHaveAttribute('type', 'password');
    await page.locator('#field-connectionUrl').fill('ldaps://ldap.injoignable.invalid:636');
    await page.locator('#field-usersDn').fill('ou=people,dc=injoignable,dc=invalid');
    await page.locator('#field-bindDn').fill('cn=graal,dc=injoignable,dc=invalid');
    await page.locator('#field-bindCredential').fill('valeur-factice-liaison');
    await page.getByTestId('identity-provider-form-submit').click();
    // 400 IDENTITY_PROVIDER_INVALID : le message du backend NOMME le problème.
    await expect(page.getByTestId('identity-provider-form-error')).toContainText('refused the bind');
    await shoot(page, 'l9-fournisseur-ldap-refuse');

    // Active Directory de la graine : configuration lue, mot de passe de liaison jamais réaffiché.
    await page.goto(`/${TENANT}/identity-providers/idp_annuaire_ad`);
    await expect(page.getByTestId('identity-provider-summary')).toContainText('DN de liaison');
    await expect(page.getByTestId('identity-provider-secret')).toHaveText('Jamais réaffiché');
    await expect(
      page.getByTestId('identity-provider-configuration').locator('[data-metadata-key="connection_url"]'),
    ).toHaveText('ldaps://ad.corp.energie-demo.test:636');
    await expect(page.getByTestId('identity-provider-redirect')).toHaveCount(0);
    await noLeak(page);
    await shoot(page, 'l9-fournisseur-ad-detail');
    await page.getByTestId('tab-definition').click();
    await expect(page.locator('#field-type')).toHaveCount(0);
    await choose(page, 'searchScope', 'Un seul niveau');
    await page.getByTestId('identity-provider-definition-submit').click();
    await expect(page.getByText('Modifications enregistrées.')).toBeVisible();
    expect(errors).toEqual([]);
    expect(resources.filter((line) => !/status of 400/u.test(line))).toEqual([]);
  });

  test('marque blanche : nom, logo, couleur principale appliqués à la console ; refus nommé', async ({
    page,
  }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/branding`);
    await expect(
      page.getByRole('navigation', { name: NAV }).getByRole('link', { name: 'Marque blanche' }),
    ).toHaveAttribute('href', `/${TENANT}/branding`);
    await shoot(page, 'l9-marque-blanche-vide');
    // Avant le formulaire : l'enregistrement du logo recharge le style, donc le formulaire.
    // Le logo se téléverse (PNG ou SVG) : servi par la console, il passe la CSP `img-src 'self'`.
    await page.getByTestId('white-label-logo-input').setInputFiles({
      name: 'logo.svg',
      mimeType: 'image/svg+xml',
      buffer: Buffer.from(
        '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><circle cx="12" cy="12" r="10"/></svg>',
      ),
    });
    await expect(page.getByText('Logo enregistré.')).toBeVisible();
    await page.locator('#field-brandName').fill('Énergie Démo');
    // Une couleur de LOCATAIRE (donnée saisie), pas une couleur d'interface : `#` + chiffres.
    const teal = `#${'0F766E'}`;
    await page.locator('#field-primaryColor').fill(teal);
    await choose(page, 'loginTheme', 'graal');
    // F9.11 : le domaine personnalisé, ramené en minuscules (le backend en fait autant).
    await page.locator('#field-customDomain').fill('Console.Energie-Demo.example');
    await page.getByTestId('white-label-form-submit').click();
    await expect(page.getByText('Marque blanche enregistrée.')).toBeVisible();
    // Appliquée à la console : nom et logo dans la barre latérale, token d'accent surchargé.
    await expect(page.getByTestId('brand-name')).toHaveText('Énergie Démo');
    await expect(page.getByTestId('brand-logo')).toHaveAttribute(
      'src',
      new RegExp(`^/api/v1/brand/${TENANT}/logo\\?v=[0-9a-f]{16}$`, 'u'),
    );
    await expect
      .poll(() => page.evaluate(() => document.documentElement.style.getPropertyValue('--g-primary')))
      .toBe(teal);
    // Et rendue : le bouton principal porte l'aplat du locataire, pas seulement le token sur `<html>`.
    const rendered = await page.evaluate((color) => {
      const probe = document.body.appendChild(document.createElement('i'));
      probe.style.color = color;
      const computed = getComputedStyle(probe).color;
      probe.remove();
      return computed;
    }, teal);
    // La souris quitte le bouton : au survol, l'aplat est adouci.
    await page.mouse.move(0, 0);
    await expect(page.getByTestId('white-label-form-submit')).toHaveCSS('background-color', rendered);
    await expect(page.getByTestId('white-label-swatch')).toBeVisible();
    await expect(page.locator('#field-customDomain')).toHaveValue('console.energie-demo.example');
    await shoot(page, 'l9-marque-blanche');

    // Une couleur mal formée est refusée avant le réseau (même règle que le backend).
    await page.locator('#field-primaryColor').fill('teal');
    await page.getByTestId('white-label-form-submit').click();
    await expect(page.locator('#field-primaryColor')).toHaveAttribute('aria-invalid', 'true');
    await page.locator('#field-primaryColor').fill(teal);
    // Un domaine avec schéma est refusé avant le réseau.
    await page.locator('#field-customDomain').fill('https://console.energie-demo.example');
    await page.getByTestId('white-label-form-submit').click();
    await expect(page.locator('#field-customDomain')).toHaveAttribute('aria-invalid', 'true');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test('double facteur (F8.8) : politique relue, imposée aux administrateurs, puis levée', async ({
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
    await shoot(page, 'l9-double-facteur');
    await choose(page, 'policy', 'Non imposé');
    await page.getByTestId('mfa-form-submit').click();
    await expect(page.getByTestId('mfa-current-policy')).toHaveText('Aucun second facteur n’est imposé.');
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
});

test.describe('membres d’un projet', () => {
  test('depuis la vue d’ensemble : qui a accès, ajouter un membre, révoquer', async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, PROJECT);
    await page.getByTestId('overview-members').click();
    await atPath(page, `${PROJECT}/members`);
    const members = page.getByTestId('project-members');
    await expect(members.getByRole('row', { name: /agent-mcp/u })).toContainText('Project Contributor');
    await expect(members.getByRole('row', { name: /Yanis Benali/u })).toContainText('Project Reader');
    await noLeak(page);
    await shoot(page, 'l4-projet-membres');

    await page.getByTestId('resource-list-primary-action').click();
    await atPath(page, `${PROJECT}/members/new`);
    await choose(page, 'principalUser', 'Claire Dupont');
    await choose(page, 'roleId', 'Project Contributor');
    await shoot(page, 'l4-projet-membre-ajout');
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
