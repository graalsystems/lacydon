// SPDX-License-Identifier: Apache-2.0
import { afterEach, describe, expect, it } from 'vitest';
import { NAV_GROUPS } from '@/components/shell/nav';
import { pickProject, projectHref, recallProject, rememberProject } from './current-project';
import { navTarget, projectSectionOf } from './nav-targets';

/**
 * The REAL route files (TanStack Router file-based tree), converted to URL patterns:
 * `routes/$tenant/projects/$projectId/endpoints/index.tsx` → `^/[^/]+/projects/[^/]+/endpoints$`.
 * Only the glob keys are used: no route module is loaded.
 */
const ROUTES = Object.keys(import.meta.glob('/src/routes/**/*.tsx')).map((file) => {
  const path = file
    .replace(/^\/src\/routes/u, '')
    .replace(/\.tsx$/u, '')
    .replace(/\/index$/u, '')
    .replace(/^\/__root$/u, '');
  const pattern = path
    .split('/')
    .map((segment) => (segment.startsWith('$') ? '[^/]+' : segment.replace(/[.*+?^{}()|[\]\\]/gu, '\\$&')))
    .join('/');
  return new RegExp(`^${pattern || '/'}$`, 'u');
});

describe('the project is in the URL', () => {
  afterEach(() => window.localStorage.clear());

  it('in a project, overview, jobs and workflows point to ITS URLs', () => {
    expect(navTarget('energie-demo', 'prj_meteo', 'overview')).toBe('/energie-demo/projects/prj_meteo');
    expect(navTarget('energie-demo', 'prj_meteo', 'jobs')).toBe('/energie-demo/projects/prj_meteo/jobs');
    expect(navTarget('energie-demo', 'prj_meteo', 'workflows')).toBe(
      '/energie-demo/projects/prj_meteo/workflows',
    );
  });

  it('outside a project, these three entries go through the tenant redirect (never a guessed project)', () => {
    expect(navTarget('energie-demo', undefined, 'overview')).toBe('/energie-demo/overview');
    expect(navTarget('energie-demo', undefined, 'jobs')).toBe('/energie-demo/jobs');
    expect(navTarget('energie-demo', undefined, 'workflows')).toBe('/energie-demo/workflows');
  });

  it('lot L5: NO navigation entry is inert — each points to an existing route', () => {
    const items = NAV_GROUPS.flatMap((group) => group.items).map((item) => item.id);
    // Project open or not: both target shapes must lead to a screen.
    for (const projectId of ['prj_meteo', undefined]) {
      const inert = items.filter((id) => navTarget('energie-demo', projectId, id) === undefined);
      expect(inert, `entries without a target (project ${projectId ?? 'none'})`).toEqual([]);
      const dead = items
        .map((id) => ({ id, href: navTarget('energie-demo', projectId, id) ?? '' }))
        .filter(({ href }) => !ROUTES.some((route) => route.test(href)))
        .map(({ id, href }) => `${id} → ${href}`);
      expect(dead, 'targets without a route file (dead link)').toEqual([]);
    }
    // The count is frozen: adding an entry to `nav.ts` without a screen makes this test fail.
    // 33 with sessions (ADR 0042 §6); 36 with lot L01 (invoices, transactions, payment methods);
    // 37 with white labeling (F9.11, L09); 38 with two-factor authentication (F8.8, L09 wave 2);
    // 39 with orchestration ("Triggers", L06); 45 with the six AI and agent entries (L08);
    // 47 with connections and lineage (L07); 48 with the glossary (catalog governance); 49 with
    // the vCPU subscription (ADR 0089: self-hosted and platform administrator only, guard of ConsoleShell);
    // 50 with "Pricing" (ADR 0089: per-minute price list and calculator, every tenant member).
    // 51 with "Secret vault" (ADR 0095: the tenant's external vault, `/tenant/admin`).
    // 52 with "Kerberos" (ADR 0114, KG2e: the tenant's managed KDC, administration).
    // 54 with "Storage" and "Storage engines" (ADR 0120: managed stores, engine policy).
    // 55 with "Kerberos identities" (ADR 0114, lot K2: identities of a project).
    expect(items).toHaveLength(55);
    expect(navTarget('energie-demo', undefined, 'pricing')).toBe('/energie-demo/billing/pricing');
    expect(navTarget('energie-demo', undefined, 'subscription')).toBe('/energie-demo/subscription');
  });

  it('2026-11-04: the scope of each group of `nav.ts` tells the truth about its target (Project / Organization block)', () => {
    for (const group of NAV_GROUPS) {
      for (const item of group.items) {
        const inProject = navTarget('energie-demo', 'prj_meteo', item.id) ?? '';
        if (group.scope === 'project') {
          // An entry of the "Project" block leads INTO the open project…
          expect(projectSectionOf(item.id), item.id).toBeDefined();
          expect(inProject, item.id).toMatch(/^\/energie-demo\/projects\/prj_meteo(\/|$)/u);
        } else {
          // … an organization entry does not depend on it: same target, project open or not.
          expect(projectSectionOf(item.id), item.id).toBeUndefined();
          expect(inProject, item.id).toBe(navTarget('energie-demo', undefined, item.id));
          expect(inProject, item.id).not.toMatch(/\/projects\/prj_meteo/u);
        }
      }
    }
    // The "Project" block is a single group, at the top.
    expect(NAV_GROUPS[0]?.scope).toBe('project');
    expect(NAV_GROUPS.filter((group) => group.scope === 'project')).toHaveLength(1);
  });

  it('lot L5: administration and execution targets', () => {
    for (const projectId of ['prj_meteo', undefined]) {
      expect(navTarget('energie-demo', projectId, 'activity')).toBe('/energie-demo/notifications');
      expect(navTarget('energie-demo', projectId, 'jupyter')).toBe('/energie-demo/jupyter');
      expect(navTarget('energie-demo', projectId, 'vscode')).toBe('/energie-demo/vscode');
      expect(navTarget('energie-demo', projectId, 'rstudio')).toBe('/energie-demo/rstudio');
      expect(navTarget('energie-demo', projectId, 'usage')).toBe('/energie-demo/usage');
      expect(navTarget('energie-demo', projectId, 'quotas')).toBe('/energie-demo/resources/quotas');
      expect(navTarget('energie-demo', projectId, 'instanceTypes')).toBe(
        '/energie-demo/resources/instance-types',
      );
      expect(navTarget('energie-demo', projectId, 'infrastructures')).toBe(
        '/energie-demo/resources/infrastructures',
      );
      expect(navTarget('energie-demo', projectId, 'devices')).toBe('/energie-demo/resources/devices');
      expect(navTarget('energie-demo', projectId, 'runtimes')).toBe('/energie-demo/runtimes');
      expect(navTarget('energie-demo', projectId, 'tickets')).toBe('/energie-demo/support');
      expect(navTarget('energie-demo', projectId, 'firewall')).toBe('/energie-demo/firewall');
      expect(navTarget('energie-demo', projectId, 'bridges')).toBe('/energie-demo/bridges');
      expect(navTarget('energie-demo', projectId, 'streams')).toBe('/energie-demo/streams');
    }
    // Serving endpoints live under the project, like experiments.
    expect(navTarget('energie-demo', 'prj_meteo', 'endpoints')).toBe(
      '/energie-demo/projects/prj_meteo/endpoints',
    );
    expect(navTarget('energie-demo', undefined, 'endpoints')).toBe('/energie-demo/endpoints');
  });

  it('lot L08: gateway and policies at tenant level, the rest under the project', () => {
    for (const projectId of ['prj_meteo', undefined]) {
      expect(navTarget('energie-demo', projectId, 'llmGateway')).toBe('/energie-demo/llm');
      expect(navTarget('energie-demo', projectId, 'agentPolicies')).toBe('/energie-demo/agent-policies');
    }
    expect(navTarget('energie-demo', 'prj_meteo', 'assistant')).toBe(
      '/energie-demo/projects/prj_meteo/assistant',
    );
    expect(navTarget('energie-demo', 'prj_meteo', 'codeAssistant')).toBe(
      '/energie-demo/projects/prj_meteo/code-assistant',
    );
    expect(navTarget('energie-demo', 'prj_meteo', 'agents')).toBe('/energie-demo/projects/prj_meteo/agents');
    expect(navTarget('energie-demo', 'prj_meteo', 'llmKeys')).toBe(
      '/energie-demo/projects/prj_meteo/llm-keys',
    );
    // Outside a project: the tenant redirect, to the section path (`code-assistant`, not `codeAssistant`).
    expect(navTarget('energie-demo', undefined, 'codeAssistant')).toBe('/energie-demo/code-assistant');
    expect(navTarget('energie-demo', undefined, 'llmKeys')).toBe('/energie-demo/llm-keys');
  });

  it('lot L4: members, tokens, secrets and libraries live at tenant level, project open or not', () => {
    for (const projectId of ['prj_meteo', undefined]) {
      expect(navTarget('energie-demo', projectId, 'members')).toBe('/energie-demo/members');
      expect(navTarget('energie-demo', projectId, 'tokens')).toBe('/energie-demo/tokens');
      expect(navTarget('energie-demo', projectId, 'secrets')).toBe('/energie-demo/secrets');
      expect(navTarget('energie-demo', projectId, 'libraries')).toBe('/energie-demo/libraries');
    }
  });

  it('lot L3: experiments live under the project, the model registry at tenant level', () => {
    expect(navTarget('energie-demo', 'prj_meteo', 'experiments')).toBe(
      '/energie-demo/projects/prj_meteo/experiments',
    );
    // Outside a project: the tenant redirect (last opened project, or the empty state).
    expect(navTarget('energie-demo', undefined, 'experiments')).toBe('/energie-demo/experiments');
    for (const projectId of ['prj_meteo', undefined])
      expect(navTarget('energie-demo', projectId, 'models')).toBe('/energie-demo/models');
    expect(projectHref('energie-demo', 'prj_meteo', 'experiments')).toBe(
      '/energie-demo/projects/prj_meteo/experiments',
    );
  });

  it('lot L01: invoices, transactions and payment methods live at tenant level, project open or not', () => {
    for (const projectId of ['prj_meteo', undefined]) {
      expect(navTarget('energie-demo', projectId, 'invoices')).toBe('/energie-demo/billing/invoices');
      expect(navTarget('energie-demo', projectId, 'transactions')).toBe('/energie-demo/billing/transactions');
      expect(navTarget('energie-demo', projectId, 'paymentMethods')).toBe(
        '/energie-demo/billing/payment-methods',
      );
    }
  });

  it('lot L2: buckets, catalog and SQL warehouses live at tenant level, project open or not', () => {
    for (const projectId of ['prj_meteo', undefined]) {
      expect(navTarget('energie-demo', projectId, 'buckets')).toBe('/energie-demo/buckets');
      expect(navTarget('energie-demo', projectId, 'catalog')).toBe('/energie-demo/catalog');
      expect(navTarget('energie-demo', projectId, 'sql')).toBe('/energie-demo/sql');
    }
  });

  it('lot L07: connections live under the project, lineage at tenant level', () => {
    expect(navTarget('energie-demo', 'prj_meteo', 'connections')).toBe(
      '/energie-demo/projects/prj_meteo/connections',
    );
    expect(navTarget('energie-demo', undefined, 'connections')).toBe('/energie-demo/connections');
    for (const projectId of ['prj_meteo', undefined])
      expect(navTarget('energie-demo', projectId, 'lineage')).toBe('/energie-demo/lineage');
  });

  it('the remembered project is reused only if it still exists; otherwise the first of the list', () => {
    expect(pickProject(['prj_a', 'prj_b'], 'prj_b')).toBe('prj_b');
    expect(pickProject(['prj_a', 'prj_b'], 'prj_deleted')).toBe('prj_a');
    expect(pickProject([], 'prj_b')).toBeUndefined();
  });

  it('the last opened project is remembered per tenant', () => {
    rememberProject('energie-demo', 'prj_meteo');
    expect(recallProject('energie-demo')).toBe('prj_meteo');
    expect(recallProject('northern-council')).toBeUndefined();
    expect(projectHref('energie-demo', 'prj_meteo', 'jobs')).toBe('/energie-demo/projects/prj_meteo/jobs');
  });
});
