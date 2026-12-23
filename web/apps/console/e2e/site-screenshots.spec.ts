// SPDX-License-Identifier: Apache-2.0
import { mkdirSync, readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Console captures PUBLISHED BY THE graal.systems SITE (allow list:
 * `web/apps/site/scripts/copy-screenshots.mjs`). Replayable:
 *
 *   export LD_LIBRARY_PATH=$HOME/.cache/graal-playwright-libs/usr/lib/x86_64-linux-gnu:$LD_LIBRARY_PATH
 *   GRAAL_E2E_PORT=5197 pnpm -C web/apps/console exec playwright test e2e/site-screenshots.spec.ts
 *
 * (Without `GRAAL_E2E_PORT`, Playwright silently REUSES a console already served on 5173 — that of
 * another worktree — and captures its code, not the branch's.)
 *
 * A CAPTURE IS A CLAIM (apps/site/CLAUDE.md, rules 11 and 12): REAL INTERFACE, FICTITIOUS
 * DATA. These are the real console routes served by Vite, on the MSW mocks (tenant
 * `energie-demo`, project `conso-energie`, invented people) — neither the design lab, nor a deployed
 * platform. Each screen is also a smoke test: no console error tolerated. What is "staged"
 * is staged through user gestures (open a panel, move the canvas, choose a
 * block) or through the API the MCP server itself calls (`POST /notifications`), never through CSS
 * injected into the page.
 *
 * Three settings make the images stable from one run to the next:
 *   - FROZEN CLOCK (`page.clock.setFixedTime`) at `NOW` of `features/design-lab/fixtures.ts`,
 *     the reference instant of all MSW seeds (2026-09-24 14:32, Europe/Paris): relative
 *     dates read "il y a 4 min", not "la semaine dernière" (captures of 2026-10-02);
 *   - 1440 × 900 in FRENCH, dark AND light (`<nom>.png` and `<nom>-light.png`, the convention
 *     the site's `Screenshot.astro` recognizes);
 *   - STABLE page before each capture (no skeleton, no loading indicator, fonts and
 *     images loaded, animations cut, pointer put away), captured IN THE VIEWPORT (not `fullPage`).
 *
 * Destination: `docs/design/site/` (PNGs tracked by git). Like `routes.spec.ts`, running this file
 * REWRITES these PNGs: read `git status` before committing.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/site');
const TENANT = 'energie-demo';
const PROJECT_HOME = `/${TENANT}/projects/prj_conso`;
const MODES = ['dark', 'light'] as const;
type Mode = (typeof MODES)[number];

/**
 * The reference instant of the MSW seeds, read from the fixtures rather than copied: if `NOW`
 * moves, the captures follow. (No `import`: the fixtures pull in `@/` aliases that the e2e
 * TypeScript project does not resolve.)
 */
const FIXTURES = resolve(import.meta.dirname, '../src/features/design-lab/fixtures.ts');
const NOW_LITERAL = /export const NOW = new Date\('([^']+)'\)/u.exec(readFileSync(FIXTURES, 'utf8'))?.[1];
if (!NOW_LITERAL) throw new Error(`site-screenshots: NOW not found in ${FIXTURES}`);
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

/** Clock, language and mode set BEFORE the page's first script. */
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
 * Parks the pointer in a neutral corner of the top bar (no hover, no tooltip):
 * Chromium applies hover under a still pointer, a table row would light up.
 */
async function parkPointer(page: Page) {
  await page.mouse.move(1438, 46);
}

/** No visible skeleton or loading indicator, fonts and images loaded. */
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
 * The "Live activity" feed of the Agents panel is fed by `GET /notifications` (agent
 * notifications: `vars.actor`, `vars.tool`, `vars.target`, `vars.at`). The seed carries only one, without
 * `target` ("agent-mcp a lancé Claude Code a lancé conso-regionale-daily"): we set up an agent session
 * through the API, as the MCP server does (`POST /notifications`). The backend keeps the last
 * 10: ten notifications replace the seed. The mock puts them at the head (`unshift`) and the
 * console reverses the list: we write them from the most RECENT to the oldest so that the feed reads from
 * newest to oldest, as against the real backend. Timestamps consistent with the seeds.
 * The ten entries (four of which on two lines) fill the panel down to the bottom of the window:
 * the "Connect an agent" section stays below the fold, instead of being cut there.
 */
const AGENT_SESSION: { tool: string; target: string; secondsBefore: number }[] = [
  { tool: 'get_run_logs', target: 'run #1284', secondsBefore: 22 },
  { tool: 'list_jobs', target: 'conso-energie', secondsBefore: 63 },
  { tool: 'get_run_logs', target: 'run #1284', secondsBefore: 160 },
  // run #1284 starts at NOW − 252 s (`JOBS` of the fixtures): it is this launch.
  { tool: 'run_job', target: 'conso-regionale-daily', secondsBefore: 252 },
  { tool: 'schedule_job', target: 'conso-regionale-daily (0 6 * * *)', secondsBefore: 319 },
  { tool: 'upload_code', target: 'jobs/conso_regionale.py', secondsBefore: 357 },
  { tool: 'get_costs', target: 'conso-energie', secondsBefore: 1_540 },
  { tool: 'upload_code', target: 'jobs/regression_conso.py', secondsBefore: 1_805 },
  // run #58 (regression-conso-temperature) fails at NOW − 1,980 s: the agent reads its logs.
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
 * The canvas takes the height of the block library (≈ 1,600 px for 37 blocks) and `fitView`
 * centers the pipeline in it: with a 900 px window, the four blocks fall BELOW the fold.
 * We do what the user would do: drag the canvas background to bring the pipeline back up to the
 * middle of the visible part (same zoom, that of `fitView`).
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
    // A point of the canvas BACKGROUND (neither block nor link), at the bottom of the visible part.
    let startY = visibleBottom - 12;
    while (
      startY > visibleTop &&
      !document.elementFromPoint(x, startY)?.classList.contains('react-flow__pane')
    ) {
      startY -= 8;
    }
    return { x, startY, dy: Math.round((visibleTop + visibleBottom) / 2 - (top + bottom) / 2) };
  });
  if (!geometry) throw new Error('site-screenshots: canvas or blocks not found');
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

/** Collapses the sidebar (user gesture) when a screen header runs out of room. */
async function collapseSidebar(page: Page) {
  await page.getByRole('button', { name: 'Réduire la barre latérale' }).first().click();
  await expect(page.locator('[data-slot="sidebar"]').first()).toHaveAttribute('data-state', 'collapsed');
}

type Scene = {
  /** Name of the capture, without mode suffix. */
  name: string;
  title: string;
  path: string;
  /** Waits for the screen's own content, then stages it (user gestures). */
  ready: (page: Page) => Promise<void>;
  /** False when the pointer is part of the scene (hovered menu item). */
  park?: boolean;
};

const SCENES: Scene[] = [
  {
    name: 'console-jobs',
    title: 'job list of the project',
    path: `${PROJECT_HOME}/jobs`,
    ready: async (page) => {
      await expect(page.getByRole('heading', { name: 'Jobs', level: 1 })).toBeVisible();
      await expect(page.getByRole('link', { name: 'conso-regionale-daily' })).toBeVisible();
    },
  },
  {
    name: 'console-agents-mcp',
    title: 'job list, Agents panel open on the activity feed',
    path: `${PROJECT_HOME}/jobs`,
    ready: async (page) => {
      await expect(page.getByRole('link', { name: 'conso-regionale-daily' })).toBeVisible();
      await postAgentSession(page);
      // The shortcut of the header "Agents" button: a click would leave its tooltip open.
      await page.keyboard.press('Control+j');
      const panel = page.getByRole('complementary', { name: 'Agents' });
      await expect(panel).toBeVisible();
      // The list is re-read every 4 s (`NOTIFICATIONS_POLL_MS`): the feed arrives at the latest then.
      await expect(panel.locator('ol > li')).toHaveCount(AGENT_SESSION.length, { timeout: 15_000 });
      await expect(panel.locator('ol > li').first()).toContainText('a lu les logs de');
      await expect(panel).toContainText('agent-mcp');
      // The panel keeps its 400 px: nothing overflows off screen (feed times included).
      const overflow = await panel.evaluate((aside) => aside.scrollWidth - aside.clientWidth);
      expect(overflow).toBe(0);
      await expect(panel.locator('ol > li time').first()).toBeInViewport();
    },
  },
  {
    name: 'console-run-logs',
    title: 'details of a run and its logs',
    path: `${PROJECT_HOME}/jobs/job_8f2c/runs/run_01J8Z6K4Q2`,
    ready: async (page) => {
      await expect(page.getByRole('heading', { name: /Run #1284/ })).toBeVisible();
      const log = page.getByRole('log', { name: 'Journal du run' });
      await expect(log).toBeVisible();
      await expect(log).toContainText('TaskSetManager');
    },
  },
  {
    name: 'editeur-canvas',
    title: 'low-code editor, canvas and properties of a block',
    path: `/${TENANT}/editor/gph_conso`,
    ready: async (page) => {
      await expect(page.getByTestId('editor')).toBeVisible();
      await expect(page.locator('.react-flow__node')).toHaveCount(4);
      await expect(page.getByTestId('editor-valid')).toBeVisible();
      await bringPipelineIntoView(page);
      await page.locator('.react-flow__node').filter({ hasText: 'Agréger' }).click();
      await expect(page.getByTestId('editor-properties')).toBeVisible();
      // The click must not have scrolled the page: the editor header stays on screen.
      expect(await page.evaluate(() => window.scrollY)).toBe(0);
    },
  },
  {
    name: 'editeur-export',
    title: 'low-code editor, code export',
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
      // The menu reopened next to the confirmation: both export languages remain readable.
      // Wait for it to be REALLY closed: reopened during its exit animation, it does not come back.
      await expect(page.getByRole('menu')).toHaveCount(0);
      await page.getByTestId('editor-export').click();
      await page.getByTestId('editor-export-pyspark').hover();
      await expect(page.getByTestId('editor-export-pandas')).toBeVisible();
      await expect(page.getByText('Code pyspark exporté.')).toBeVisible();
    },
  },
  {
    name: 'project-vue-set',
    title: 'overview of a project',
    path: PROJECT_HOME,
    ready: async (page) => {
      await expect(page.getByTestId('project-overview')).toBeVisible();
      await expect(
        page.getByTestId('overview-runs').locator('[data-status="succeeded"]').first(),
      ).toBeVisible();
      // With the bar expanded, the title came out as "Vue d'ens…": the five header actions and the
      // project description do not fit with it in 1,200 px.
      await collapseSidebar(page);
      const title = page.locator('main h1').first();
      await expect(title).toHaveText('Vue d’ensemble');
      // The bar collapses with a transition (~200 ms): we wait for the title to have its full width.
      await expect.poll(() => title.evaluate((h1) => h1.scrollWidth - h1.clientWidth)).toBe(0);
    },
  },
  {
    name: 'workflow-events',
    title: 'events of a workflow run',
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
     * Proposed as a replacement for `workflow-events`, which reads like an event timeline.
     * Since 2026-11-04, a workflow's summary shows its graph (colored by the last run), the
     * schedule in plain words and, below, the "Steps" table (type, dependencies, retries).
     */
    name: 'workflow-dag',
    title: 'details of a workflow: schedule and steps',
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
    title: 'sign-ins to the organization (route /audit)',
    path: `/${TENANT}/audit`,
    ready: async (page) => {
      await expect(page.getByTestId('audit-list')).toBeVisible();
      await expect(page.locator('[data-audit-agent="true"]').first()).toBeVisible();
    },
  },
  {
    name: 'roles',
    title: 'roles of the organization',
    path: `/${TENANT}/roles`,
    ready: async (page) => {
      await expect(page.getByTestId('roles-list')).toBeVisible();
      await expect(page.getByTestId('roles-list-range')).toContainText('5');
    },
  },
  {
    name: 'assignations',
    title: 'role assignments',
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
