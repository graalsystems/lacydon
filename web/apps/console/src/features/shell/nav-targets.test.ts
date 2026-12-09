// SPDX-License-Identifier: Apache-2.0
import { afterEach, describe, expect, it } from 'vitest';
import { NAV_GROUPS } from '@/components/shell/nav';
import { pickProject, projectHref, recallProject, rememberProject } from './current-project';
import { navTarget, projectSectionOf } from './nav-targets';

/**
 * Les fichiers de route RÉELS (arbre file-based de TanStack Router), convertis en motifs d'URL :
 * `routes/$tenant/projects/$projectId/endpoints/index.tsx` → `^/[^/]+/projects/[^/]+/endpoints$`.
 * Seules les clés du glob servent : aucun module de route n'est chargé.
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

describe('le projet est dans l’URL', () => {
  afterEach(() => window.localStorage.clear());

  it('dans un projet, vue d’ensemble, jobs et workflows pointent sur SES URL', () => {
    expect(navTarget('energie-demo', 'prj_meteo', 'overview')).toBe('/energie-demo/projects/prj_meteo');
    expect(navTarget('energie-demo', 'prj_meteo', 'jobs')).toBe('/energie-demo/projects/prj_meteo/jobs');
    expect(navTarget('energie-demo', 'prj_meteo', 'workflows')).toBe(
      '/energie-demo/projects/prj_meteo/workflows',
    );
  });

  it('hors projet, ces trois entrées passent par la redirection du tenant (jamais un projet deviné)', () => {
    expect(navTarget('energie-demo', undefined, 'overview')).toBe('/energie-demo/overview');
    expect(navTarget('energie-demo', undefined, 'jobs')).toBe('/energie-demo/jobs');
    expect(navTarget('energie-demo', undefined, 'workflows')).toBe('/energie-demo/workflows');
  });

  it('lot L5 : AUCUNE entrée de navigation n’est inerte — chacune pointe sur une route qui existe', () => {
    const items = NAV_GROUPS.flatMap((group) => group.items).map((item) => item.id);
    // Projet ouvert ou non : les deux formes de cible doivent mener à un écran.
    for (const projectId of ['prj_meteo', undefined]) {
      const inert = items.filter((id) => navTarget('energie-demo', projectId, id) === undefined);
      expect(inert, `entrées sans cible (projet ${projectId ?? 'aucun'})`).toEqual([]);
      const dead = items
        .map((id) => ({ id, href: navTarget('energie-demo', projectId, id) ?? '' }))
        .filter(({ href }) => !ROUTES.some((route) => route.test(href)))
        .map(({ id, href }) => `${id} → ${href}`);
      expect(dead, 'cibles sans fichier de route (lien mort)').toEqual([]);
    }
    // Le compte est figé : ajouter une entrée à `nav.ts` sans écran fait échouer ce test.
    // 33 avec les sessions (ADR 0042 §6) ; 36 avec le lot L01 (factures, transactions, moyens de paiement) ;
    // 37 avec la marque blanche (F9.11, L09) ; 38 avec le double facteur (F8.8, L09 vague 2) ;
    // 39 avec l'orchestration (« Déclencheurs », L06) ; 45 avec les six entrées IA et agents (L08) ;
    // 47 avec les connexions et le lignage (L07) ; 48 avec le glossaire (gouvernance du catalogue) ; 49 avec
    // l'abonnement au vCPU (ADR 0089 : self-hosted et administrateur de la plateforme seulement, garde de ConsoleShell) ;
    // 50 avec « Tarifs » (ADR 0089 : grille à la minute et calculatrice, tout membre du locataire).
    // 51 avec « Coffre des secrets » (ADR 0095 : coffre externe du locataire, `/tenant/admin`).
    // 52 avec « Kerberos » (ADR 0114, KG2e : le KDC géré du locataire, administration).
    // 54 avec « Stockage » et « Moteurs de stockage » (ADR 0120 : magasins gérés, politique des moteurs).
    // 55 avec « Identités Kerberos » (ADR 0114, lot K2 : identités d'un projet).
    expect(items).toHaveLength(55);
    expect(navTarget('energie-demo', undefined, 'pricing')).toBe('/energie-demo/billing/pricing');
    expect(navTarget('energie-demo', undefined, 'subscription')).toBe('/energie-demo/subscription');
  });

  it('2026-11-04 : la portée de chaque groupe de `nav.ts` dit vrai sur sa cible (bloc Projet / Organisation)', () => {
    for (const group of NAV_GROUPS) {
      for (const item of group.items) {
        const inProject = navTarget('energie-demo', 'prj_meteo', item.id) ?? '';
        if (group.scope === 'project') {
          // Une entrée du bloc « Projet » mène DANS le projet ouvert…
          expect(projectSectionOf(item.id), item.id).toBeDefined();
          expect(inProject, item.id).toMatch(/^\/energie-demo\/projects\/prj_meteo(\/|$)/u);
        } else {
          // … une entrée de l'organisation n'en dépend pas : même cible, projet ouvert ou non.
          expect(projectSectionOf(item.id), item.id).toBeUndefined();
          expect(inProject, item.id).toBe(navTarget('energie-demo', undefined, item.id));
          expect(inProject, item.id).not.toMatch(/\/projects\/prj_meteo/u);
        }
      }
    }
    // Le bloc « Projet » est un seul groupe, en tête.
    expect(NAV_GROUPS[0]?.scope).toBe('project');
    expect(NAV_GROUPS.filter((group) => group.scope === 'project')).toHaveLength(1);
  });

  it('lot L5 : cibles de l’administration et de l’exécution', () => {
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
    // Les endpoints de serving vivent sous le projet, comme les expériences.
    expect(navTarget('energie-demo', 'prj_meteo', 'endpoints')).toBe(
      '/energie-demo/projects/prj_meteo/endpoints',
    );
    expect(navTarget('energie-demo', undefined, 'endpoints')).toBe('/energie-demo/endpoints');
  });

  it('lot L08 : passerelle et politiques au niveau du locataire, le reste sous le projet', () => {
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
    // Hors projet : la redirection du tenant, au chemin de la section (`code-assistant`, pas `codeAssistant`).
    expect(navTarget('energie-demo', undefined, 'codeAssistant')).toBe('/energie-demo/code-assistant');
    expect(navTarget('energie-demo', undefined, 'llmKeys')).toBe('/energie-demo/llm-keys');
  });

  it('lot L4 : membres, jetons, secrets et librairies vivent au niveau du tenant, projet ouvert ou non', () => {
    for (const projectId of ['prj_meteo', undefined]) {
      expect(navTarget('energie-demo', projectId, 'members')).toBe('/energie-demo/members');
      expect(navTarget('energie-demo', projectId, 'tokens')).toBe('/energie-demo/tokens');
      expect(navTarget('energie-demo', projectId, 'secrets')).toBe('/energie-demo/secrets');
      expect(navTarget('energie-demo', projectId, 'libraries')).toBe('/energie-demo/libraries');
    }
  });

  it('lot L3 : les expériences vivent sous le projet, le registre de modèles au niveau du tenant', () => {
    expect(navTarget('energie-demo', 'prj_meteo', 'experiments')).toBe(
      '/energie-demo/projects/prj_meteo/experiments',
    );
    // Hors projet : la redirection du tenant (dernier projet ouvert, ou l'état vide).
    expect(navTarget('energie-demo', undefined, 'experiments')).toBe('/energie-demo/experiments');
    for (const projectId of ['prj_meteo', undefined])
      expect(navTarget('energie-demo', projectId, 'models')).toBe('/energie-demo/models');
    expect(projectHref('energie-demo', 'prj_meteo', 'experiments')).toBe(
      '/energie-demo/projects/prj_meteo/experiments',
    );
  });

  it('lot L01 : factures, transactions et moyens de paiement vivent au niveau du tenant, projet ouvert ou non', () => {
    for (const projectId of ['prj_meteo', undefined]) {
      expect(navTarget('energie-demo', projectId, 'invoices')).toBe('/energie-demo/billing/invoices');
      expect(navTarget('energie-demo', projectId, 'transactions')).toBe('/energie-demo/billing/transactions');
      expect(navTarget('energie-demo', projectId, 'paymentMethods')).toBe(
        '/energie-demo/billing/payment-methods',
      );
    }
  });

  it('lot L2 : buckets, catalogue et entrepôts SQL vivent au niveau du tenant, projet ouvert ou non', () => {
    for (const projectId of ['prj_meteo', undefined]) {
      expect(navTarget('energie-demo', projectId, 'buckets')).toBe('/energie-demo/buckets');
      expect(navTarget('energie-demo', projectId, 'catalog')).toBe('/energie-demo/catalog');
      expect(navTarget('energie-demo', projectId, 'sql')).toBe('/energie-demo/sql');
    }
  });

  it('lot L07 : les connexions vivent sous le projet, le lignage au niveau du tenant', () => {
    expect(navTarget('energie-demo', 'prj_meteo', 'connections')).toBe(
      '/energie-demo/projects/prj_meteo/connections',
    );
    expect(navTarget('energie-demo', undefined, 'connections')).toBe('/energie-demo/connections');
    for (const projectId of ['prj_meteo', undefined])
      expect(navTarget('energie-demo', projectId, 'lineage')).toBe('/energie-demo/lineage');
  });

  it('le projet retenu n’est repris que s’il existe encore ; sinon le premier de la liste', () => {
    expect(pickProject(['prj_a', 'prj_b'], 'prj_b')).toBe('prj_b');
    expect(pickProject(['prj_a', 'prj_b'], 'prj_supprime')).toBe('prj_a');
    expect(pickProject([], 'prj_b')).toBeUndefined();
  });

  it('le dernier projet ouvert est retenu par tenant', () => {
    rememberProject('energie-demo', 'prj_meteo');
    expect(recallProject('energie-demo')).toBe('prj_meteo');
    expect(recallProject('collectivite-nord')).toBeUndefined();
    expect(projectHref('energie-demo', 'prj_meteo', 'jobs')).toBe('/energie-demo/projects/prj_meteo/jobs');
  });
});
