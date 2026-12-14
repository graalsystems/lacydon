// SPDX-License-Identifier: Apache-2.0
import { mkdirSync, readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Captures de la console PUBLIÉES PAR LE SITE graal.systems (liste blanche :
 * `web/apps/site/scripts/copy-screenshots.mjs`). Rejouable :
 *
 *   export LD_LIBRARY_PATH=$HOME/.cache/graal-playwright-libs/usr/lib/x86_64-linux-gnu:$LD_LIBRARY_PATH
 *   GRAAL_E2E_PORT=5197 pnpm -C web/apps/console exec playwright test e2e/site-captures.spec.ts
 *
 * (Sans `GRAAL_E2E_PORT`, Playwright RÉUTILISE en silence une console déjà servie sur 5173 — celle
 * d'un autre worktree — et capture son code, pas celui de la branche.)
 *
 * UNE CAPTURE EST UN CLAIM (apps/site/CLAUDE.md, règles 11 et 12) : INTERFACE RÉELLE, DONNÉES
 * FICTIVES. Ce sont les vraies routes de la console servies par Vite, sur les mocks MSW (locataire
 * `energie-demo`, projet `conso-energie`, personnes inventées) — ni le design lab, ni une plateforme
 * déployée. Chaque écran est aussi un smoke : aucune erreur de console tolérée. Ce qui est « mis en
 * scène » l'est par des gestes d'utilisateur (ouvrir un panneau, déplacer le canevas, choisir un
 * bloc) ou par l'API que le serveur MCP appelle lui-même (`POST /notifications`), jamais par du CSS
 * injecté dans la page.
 *
 * Trois réglages rendent les images stables d'une exécution à l'autre :
 *   - HORLOGE FIGÉE (`page.clock.setFixedTime`) à `NOW` de `features/design-lab/fixtures.ts`,
 *     l'instant de référence de toutes les graines MSW (2026-09-24 14:32, Europe/Paris) : les dates
 *     relatives se lisent « il y a 4 min », pas « la semaine dernière » (captures du 2026-10-02) ;
 *   - 1440 × 900 en FRANÇAIS, sombre ET clair (`<nom>.png` et `<nom>-light.png`, la convention
 *     que `Screenshot.astro` du site reconnaît) ;
 *   - page STABLE avant chaque capture (ni squelette, ni indicateur de chargement, polices et
 *     images chargées, animations coupées, pointeur rangé), capturée EN FENÊTRE (pas `fullPage`).
 *
 * Destination : `docs/design/site/` (PNG suivis par git). Comme `routes.spec.ts`, jouer ce fichier
 * RÉÉCRIT ces PNG : lire `git status` avant de committer.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/site');
const TENANT = 'energie-demo';
const PROJECT_HOME = `/${TENANT}/projects/prj_conso`;
const MODES = ['dark', 'light'] as const;
type Mode = (typeof MODES)[number];

/**
 * L'instant de référence des graines MSW, lu dans les fixtures plutôt que recopié : si `NOW`
 * bouge, les captures suivent. (Pas d'`import` : les fixtures tirent des alias `@/` que le projet
 * TypeScript des e2e ne résout pas.)
 */
const FIXTURES = resolve(import.meta.dirname, '../src/features/design-lab/fixtures.ts');
const NOW_LITERAL = /export const NOW = new Date\('([^']+)'\)/u.exec(readFileSync(FIXTURES, 'utf8'))?.[1];
if (!NOW_LITERAL) throw new Error(`site-captures : NOW introuvable dans ${FIXTURES}`);
const NOW = new Date(NOW_LITERAL);
const before = (seconds: number) => new Date(NOW.getTime() - seconds * 1000).toISOString();

function watchConsole(page: Page): string[] {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() === 'error') errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return errors;
}

/** Horloge, langue et mode posés AVANT le premier script de la page. */
async function prepare(page: Page, mode: Mode) {
  await page.clock.setFixedTime(NOW);
  await page.addInitScript((next) => {
    localStorage.setItem('graal.lang', 'fr');
    localStorage.setItem('graal.theme', JSON.stringify({ theme: 'graal-night', mode: next }));
  }, mode);
}

async function signIn(page: Page, target: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(target)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === target);
  await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
}

/**
 * Range le pointeur dans un coin neutre de la barre supérieure (aucun survol, aucune infobulle) :
 * Chromium applique le survol sous un pointeur immobile, une ligne de tableau s'allumerait.
 */
async function parkPointer(page: Page) {
  await page.mouse.move(1438, 46);
}

/** Ni squelette ni indicateur de chargement visibles, polices et images chargées. */
async function waitForStable(page: Page) {
  await expect(
    page.locator(
      [
        '[data-slot="skeleton"]:visible',
        '[aria-busy="true"]:visible',
        '[data-slot="spinner"]:visible',
        '[data-testid="resource-loading"]:visible',
      ].join(', '),
    ),
  ).toHaveCount(0);
  await expect(page.getByText('Chargement…', { exact: true }).filter({ visible: true })).toHaveCount(0);
  await page.evaluate(() => document.fonts.ready);
  await page.waitForFunction(() => Array.from(document.images).every((image) => image.complete));
}

async function shoot(page: Page, name: string, mode: Mode) {
  await waitForStable(page);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.waitForTimeout(250);
  await waitForStable(page);
  const file = `${SHOTS}/${name}${mode === 'light' ? '-light' : ''}.png`;
  await page.screenshot({ path: file, animations: 'disabled' });
}

/**
 * Le fil « Activité en direct » du panneau Agents se nourrit de `GET /notifications` (notifications
 * d'agent : `vars.actor`, `vars.tool`, `vars.target`, `vars.at`). La graine n'en porte qu'une, sans
 * `target` (« agent-mcp a lancé Claude Code a lancé conso-regionale-daily ») : on pose une séance
 * d'agent par l'API, comme le serveur MCP le fait (`POST /notifications`). Le backend garde les 10
 * dernières : dix notifications remplacent la graine. Le mock les range en tête (`unshift`) et la
 * console renverse la liste : on les écrit de la plus RÉCENTE à la plus ancienne pour lire le fil du
 * plus récent au plus ancien, comme contre le vrai backend. Horodatages cohérents avec les graines.
 * Les dix entrées (dont quatre sur deux lignes) remplissent le panneau jusqu'au bas de la fenêtre :
 * la section « Connecter un agent » reste sous la ligne de flottaison, au lieu d'y être coupée.
 */
const AGENT_SESSION: { tool: string; target: string; secondsBefore: number }[] = [
  { tool: 'get_run_logs', target: 'run #1284', secondsBefore: 22 },
  { tool: 'list_jobs', target: 'conso-energie', secondsBefore: 63 },
  { tool: 'get_run_logs', target: 'run #1284', secondsBefore: 160 },
  // run #1284 démarre à NOW − 252 s (`JOBS` des fixtures) : c'est ce lancement.
  { tool: 'run_job', target: 'conso-regionale-daily', secondsBefore: 252 },
  { tool: 'schedule_job', target: 'conso-regionale-daily (0 6 * * *)', secondsBefore: 319 },
  { tool: 'upload_code', target: 'jobs/conso_regionale.py', secondsBefore: 357 },
  { tool: 'get_costs', target: 'conso-energie', secondsBefore: 1_540 },
  { tool: 'upload_code', target: 'jobs/regression_conso.py', secondsBefore: 1_805 },
  // run #58 (regression-conso-temperature) échoue à NOW − 1 980 s : l'agent lit ses logs.
  { tool: 'get_run_logs', target: 'run #58', secondsBefore: 1_968 },
  { tool: 'list_jobs', target: 'conso-energie', secondsBefore: 2_000 },
];

async function postAgentSession(page: Page) {
  const notifications = AGENT_SESSION.map(({ tool, target, secondsBefore }) => ({
    icon: 'agent',
    subject: `agent-mcp : ${tool}`,
    body: target,
    vars: { kind: 'agent', actor: 'agent-mcp', actor_kind: 'agent', tool, target, at: before(secondsBefore) },
  }));
  const statuses = await page.evaluate(async (items) => {
    const results: number[] = [];
    for (const item of items) {
      const response = await fetch('/api/v1/notifications', {
        method: 'POST',
        headers: { 'Content-Type': 'application/vnd.graal.systems.v1.notification+json' },
        body: JSON.stringify(item),
      });
      results.push(response.status);
    }
    return results;
  }, notifications);
  expect(statuses).toEqual(notifications.map(() => 201));
}

/**
 * Le canevas prend la hauteur de la bibliothèque de blocs (≈ 1 600 px pour 37 blocs) et `fitView`
 * y centre le pipeline : à 900 px de fenêtre, les quatre blocs tombent SOUS la ligne de flottaison.
 * On fait ce que ferait l'utilisateur : glisser le fond du canevas pour remonter le pipeline au
 * milieu de la partie visible (même zoom, celui de `fitView`).
 */
async function bringPipelineIntoView(page: Page) {
  const geometry = await page.evaluate(() => {
    const canvas = document.querySelector('.react-flow')?.getBoundingClientRect();
    const boxes = Array.from(document.querySelectorAll('.react-flow__node')).map((node) =>
      node.getBoundingClientRect(),
    );
    if (!canvas || boxes.length === 0) return undefined;
    const visibleTop = canvas.top;
    const visibleBottom = Math.min(canvas.bottom, window.innerHeight);
    const top = Math.min(...boxes.map((box) => box.top));
    const bottom = Math.max(...boxes.map((box) => box.bottom));
    const x = canvas.left + canvas.width / 2;
    // Un point du FOND du canevas (ni bloc, ni lien), au bas de la partie visible.
    let startY = visibleBottom - 12;
    while (
      startY > visibleTop &&
      !document.elementFromPoint(x, startY)?.classList.contains('react-flow__pane')
    ) {
      startY -= 8;
    }
    return { x, startY, dy: Math.round((visibleTop + visibleBottom) / 2 - (top + bottom) / 2) };
  });
  if (!geometry) throw new Error('site-captures : canevas ou blocs introuvables');
  await page.mouse.move(geometry.x, geometry.startY);
  await page.mouse.down();
  await page.mouse.move(geometry.x, geometry.startY + geometry.dy, { steps: 12 });
  await page.mouse.up();
  await expect
    .poll(async () => {
      const box = await page.locator('.react-flow__node').first().boundingBox();
      return box !== null && box.y > 0 && box.y + box.height < 900;
    })
    .toBe(true);
}

/** Replie la barre latérale (geste de l'utilisateur) quand l'en-tête d'un écran manque de place. */
async function collapseSidebar(page: Page) {
  await page.getByRole('button', { name: 'Réduire la barre latérale' }).first().click();
  await expect(page.locator('[data-slot="sidebar"]').first()).toHaveAttribute('data-state', 'collapsed');
}

type Scene = {
  /** Nom de la capture, sans suffixe de mode. */
  name: string;
  title: string;
  path: string;
  /** Attend le contenu propre à l'écran, puis le met en scène (gestes d'utilisateur). */
  ready: (page: Page) => Promise<void>;
  /** Faux quand le pointeur fait partie de la scène (élément de menu survolé). */
  park?: boolean;
};

const SCENES: Scene[] = [
  {
    name: 'console-jobs',
    title: 'liste des jobs du projet',
    path: `${PROJECT_HOME}/jobs`,
    ready: async (page) => {
      await expect(page.getByRole('heading', { name: 'Jobs', level: 1 })).toBeVisible();
      await expect(page.getByRole('link', { name: 'conso-regionale-daily' })).toBeVisible();
    },
  },
  {
    name: 'console-agents-mcp',
    title: 'liste des jobs, panneau Agents ouvert sur le fil d’activité',
    path: `${PROJECT_HOME}/jobs`,
    ready: async (page) => {
      await expect(page.getByRole('link', { name: 'conso-regionale-daily' })).toBeVisible();
      await postAgentSession(page);
      // Le raccourci du bouton « Agents » de l'en-tête : un clic laisserait son infobulle ouverte.
      await page.keyboard.press('Control+j');
      const panel = page.getByRole('complementary', { name: 'Agents' });
      await expect(panel).toBeVisible();
      // La liste est relue toutes les 4 s (`NOTIFICATIONS_POLL_MS`) : le fil arrive au plus tard là.
      await expect(panel.locator('ol > li')).toHaveCount(AGENT_SESSION.length, { timeout: 15_000 });
      await expect(panel.locator('ol > li').first()).toContainText('a lu les logs de');
      await expect(panel).toContainText('agent-mcp');
      // Le panneau garde ses 400 px : rien ne déborde hors champ (heures du fil comprises).
      const overflow = await panel.evaluate((aside) => aside.scrollWidth - aside.clientWidth);
      expect(overflow).toBe(0);
      await expect(panel.locator('ol > li time').first()).toBeInViewport();
    },
  },
  {
    name: 'console-run-logs',
    title: 'détail d’un run et ses logs',
    path: `${PROJECT_HOME}/jobs/job_8f2c/runs/run_01J8Z6K4Q2`,
    ready: async (page) => {
      await expect(page.getByRole('heading', { name: /Run #1284/ })).toBeVisible();
      const log = page.getByRole('log', { name: 'Journal du run' });
      await expect(log).toBeVisible();
      await expect(log).toContainText('TaskSetManager');
    },
  },
  {
    name: 'editeur-canevas',
    title: 'éditeur low-code, canevas et propriétés d’un bloc',
    path: `/${TENANT}/editor/gph_conso`,
    ready: async (page) => {
      await expect(page.getByTestId('editor')).toBeVisible();
      await expect(page.locator('.react-flow__node')).toHaveCount(4);
      await expect(page.getByTestId('editor-valid')).toBeVisible();
      await bringPipelineIntoView(page);
      await page.locator('.react-flow__node').filter({ hasText: 'Agréger' }).click();
      await expect(page.getByTestId('editor-properties')).toBeVisible();
      // Le clic ne doit pas avoir fait défiler la page : l'en-tête de l'éditeur reste à l'écran.
      expect(await page.evaluate(() => window.scrollY)).toBe(0);
    },
  },
  {
    name: 'editeur-export',
    title: 'éditeur low-code, export du code',
    path: `/${TENANT}/editor/gph_conso`,
    park: false,
    ready: async (page) => {
      await expect(page.locator('.react-flow__node')).toHaveCount(4);
      await expect(page.getByTestId('editor-valid')).toBeVisible();
      await bringPipelineIntoView(page);
      const download = page.waitForEvent('download');
      await page.getByTestId('editor-export').click();
      await page.getByTestId('editor-export-pyspark').click();
      await download;
      await expect(page.getByText('Code pyspark exporté.')).toBeVisible();
      // Le menu rouvert à côté de la confirmation : les deux langages d'export restent lisibles.
      // Attendre qu'il soit VRAIMENT fermé : rouvert pendant son animation de sortie, il ne revient pas.
      await expect(page.getByRole('menu')).toHaveCount(0);
      await page.getByTestId('editor-export').click();
      await page.getByTestId('editor-export-pyspark').hover();
      await expect(page.getByTestId('editor-export-pandas')).toBeVisible();
      await expect(page.getByText('Code pyspark exporté.')).toBeVisible();
    },
  },
  {
    name: 'projet-vue-ensemble',
    title: 'vue d’ensemble d’un projet',
    path: PROJECT_HOME,
    ready: async (page) => {
      await expect(page.getByTestId('project-overview')).toBeVisible();
      await expect(
        page.getByTestId('overview-runs').locator('[data-status="succeeded"]').first(),
      ).toBeVisible();
      // Barre dépliée, le titre sortait « Vue d'ens… » : les cinq actions de l'en-tête et la
      // description du projet ne tiennent pas avec lui dans 1 200 px.
      await collapseSidebar(page);
      const title = page.locator('main h1').first();
      await expect(title).toHaveText('Vue d’ensemble');
      // La barre se replie en transition (~200 ms) : on attend que le titre ait toute sa largeur.
      await expect.poll(() => title.evaluate((h1) => h1.scrollWidth - h1.clientWidth)).toBe(0);
    },
  },
  {
    name: 'workflow-evenements',
    title: 'événements d’un run de workflow',
    path: `${PROJECT_HOME}/workflows/wf_conso_daily/runs/wfr_conso_42`,
    ready: async (page) => {
      await expect(page.getByTestId('workflow-run-detail')).toBeVisible();
      await page.getByTestId('tab-events').click();
      await expect(page.getByTestId('workflow-run-events')).toBeVisible();
      await expect(page.getByTestId('workflow-run-events-range')).toContainText('12');
    },
  },
  {
    /*
     * Proposée en remplacement de `workflow-evenements`, qui se lit comme une chronologie d'événements.
     * Depuis le 2026-11-04, le résumé d'un workflow montre son graphe (coloré par le dernier run), la
     * planification en clair et, dessous, le tableau « Étapes » (type, dépendances, reprises).
     */
    name: 'workflow-dag',
    title: 'détail d’un workflow : planification et étapes',
    path: `${PROJECT_HOME}/workflows/wf_conso_daily`,
    ready: async (page) => {
      await expect(page.getByTestId('workflow-detail')).toBeVisible();
      await expect(page.getByTestId('workflow-schedule')).toContainText('0 6 * * *');
      await expect(page.getByTestId('workflow-tasks')).toBeVisible();
      await expect(page.getByTestId('workflow-tasks').locator('[data-row-id="agregation"]')).toBeVisible();
    },
  },
  {
    name: 'audit',
    title: 'connexions à l’organisation (route /audit)',
    path: `/${TENANT}/audit`,
    ready: async (page) => {
      await expect(page.getByTestId('audit-list')).toBeVisible();
      await expect(page.locator('[data-audit-agent="true"]').first()).toBeVisible();
    },
  },
  {
    name: 'roles',
    title: 'rôles de l’organisation',
    path: `/${TENANT}/roles`,
    ready: async (page) => {
      await expect(page.getByTestId('roles-list')).toBeVisible();
      await expect(page.getByTestId('roles-list-range')).toContainText('5');
    },
  },
  {
    name: 'assignations',
    title: 'affectations de rôles',
    path: `/${TENANT}/roles/assignments`,
    ready: async (page) => {
      await expect(page.getByTestId('assignments-list')).toBeVisible();
      await expect(page.getByRole('row', { name: /agent-mcp/ })).toBeVisible();
    },
  },
];

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

for (const scene of SCENES) {
  for (const mode of MODES) {
    test(`${scene.name} (${mode}) — ${scene.title}`, async ({ page }) => {
      const errors = watchConsole(page);
      await prepare(page, mode);
      await signIn(page, scene.path);
      await expect(page.locator('html')).toHaveAttribute('data-mode', mode);
      await expect(page.locator('html')).toHaveAttribute('lang', 'fr');
      await scene.ready(page);
      if (scene.park !== false) await parkPointer(page);
      await shoot(page, scene.name, mode);
      expect(errors).toEqual([]);
    });
  }
}
