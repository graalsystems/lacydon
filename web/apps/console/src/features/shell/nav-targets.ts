// SPDX-License-Identifier: Apache-2.0
import type { NavItemId } from '@/components/shell/nav';
import { adminHref } from '@/features/admin/admin-href';
import { aiHref } from '@/features/ai/ai-href';
import { billingHref } from '@/features/billing/billing-href';
import { PROJECT_SECTIONS, projectHref, type ProjectSection } from './current-project';

/**
 * Cibles des entrées de navigation (barre latérale et palette ⌘K) — un seul endroit, testé
 * (`nav-targets.test.ts`). Les entrées de `PROJECT_ITEMS` vivent sous un projet (bloc « Projet » de la
 * barre latérale, portée `project` de `nav.ts`) ; les autres sont au niveau du tenant. Depuis le lot L5, TOUTES les entrées de `nav.ts` ont une cible : le test parcourt
 * `NAV_GROUPS` et échoue sur une entrée inerte.
 */
const PROJECT_ITEMS: Partial<Record<NavItemId, ProjectSection>> = {
  overview: 'overview',
  jobs: 'jobs',
  workflows: 'workflows',
  // ML (lot L3) : une expérience appartient à un projet (`/projects/{id}/experiments`).
  experiments: 'experiments',
  // Serving (lot L5) : un endpoint appartient à un projet (`/projects/{id}/endpoints`).
  endpoints: 'endpoints',
  // Orchestration (2026-10-10) : les déclencheurs sur événement d'un projet.
  triggers: 'triggers',
  // Lot L08 : tout ce qui consomme le budget d'un projet ou porte son `project_id`.
  llmKeys: 'llmKeys',
  assistant: 'assistant',
  codeAssistant: 'codeAssistant',
  agents: 'agents',
  // Connexions de données (lot L07) : une connexion appartient à un projet (`/projects/{id}/connections`).
  connections: 'connections',
  // ADR 0114, lot K2 : une identité Kerberos appartient à un projet (`/projects/{id}/kerberos-identities`).
  kerberosIdentities: 'kerberosIdentities',
};

const TENANT_ITEMS: Partial<Record<NavItemId, (tenant: string) => string>> = {
  projects: (tenant) => `/${tenant}/projects`,
  // L'éditeur bas-code est au niveau du tenant (les graphes ne sont pas portés par un projet
  // au contrat).
  editor: (tenant) => `/${tenant}/editor`,
  // Données (lot L2) : buckets et explorateur, catalogue, entrepôts SQL. Au niveau du tenant, comme
  // au contrat (`/buckets`, `/layers`, `/datawarehouses` ne sont pas portés par un projet).
  buckets: (tenant) => `/${tenant}/buckets`,
  catalog: (tenant) => `/${tenant}/catalog`,
  // Glossaire métier (2026-10-19), au niveau du tenant comme au contrat (`/glossary/terms`).
  glossary: (tenant) => `/${tenant}/glossary`,
  sql: (tenant) => `/${tenant}/sql`,
  // ADR 0120 : magasins gérés non SQL, au niveau du tenant comme au contrat (`/datastores`).
  datastores: (tenant) => `/${tenant}/datastores`,
  // Lignage (lot L07) : au niveau du tenant, comme au contrat (`/lineage/*` n'est pas porté par un projet).
  lineage: (tenant) => `/${tenant}/lineage`,
  // ML (lot L3) : le registre de modèles est au niveau du tenant, comme au contrat (`/models`).
  models: (tenant) => `/${tenant}/models`,
  // Gouvernance (acte 7b) : rôles et affectations, journal d'audit.
  roles: (tenant) => `/${tenant}/roles`,
  audit: (tenant) => `/${tenant}/audit`,
  auditTrail: (tenant) => `/${tenant}/audit-trail`,
  branding: (tenant) => `/${tenant}/branding`,
  mfa: (tenant) => `/${tenant}/mfa`,
  // Accès (lot L4), au niveau du tenant comme au contrat : membres de l'organisation (utilisateurs,
  // d'où l'on rejoint groupes et fournisseurs d'identité), jetons d'agent et API, secrets,
  // librairies. Les membres d'UN projet vivent sous le projet (`/projects/{id}/members`), rejoints
  // depuis sa vue d'ensemble.
  members: (tenant) => `/${tenant}/members`,
  tokens: (tenant) => `/${tenant}/tokens`,
  secrets: (tenant) => `/${tenant}/secrets`,
  // ADR 0095 : le coffre des secrets du locataire (administration du locataire).
  secretStore: (tenant) => `/${tenant}/secret-store`,
  // ADR 0114 (KG2e) : le KDC Kerberos géré (administration du locataire).
  kerberos: (tenant) => `/${tenant}/kerberos`,
  libraries: (tenant) => `/${tenant}/libraries`,
  // Lot L5 (administration et exécution), au niveau du tenant comme au contrat. « Activité » est la
  // page complète des notifications ; Jupyter, VS Code et RStudio ouvrent la liste des espaces de
  // travail de CE type.
  activity: (tenant) => adminHref.notifications(tenant),
  streams: (tenant) => adminHref.streams(tenant),
  jupyter: (tenant) => adminHref.workspacesOfKind(tenant, 'jupyter'),
  vscode: (tenant) => adminHref.workspacesOfKind(tenant, 'vscode'),
  rstudio: (tenant) => adminHref.workspacesOfKind(tenant, 'rstudio'),
  sessions: (tenant) => `/${tenant}/sessions`,
  infrastructures: (tenant) => adminHref.infrastructures(tenant),
  instanceTypes: (tenant) => adminHref.instanceTypes(tenant),
  datastoreEngines: (tenant) => adminHref.datastoreEngines(tenant),
  runtimes: (tenant) => adminHref.runtimes(tenant),
  devices: (tenant) => adminHref.devices(tenant),
  bridges: (tenant) => adminHref.bridges(tenant),
  firewall: (tenant) => adminHref.firewall(tenant),
  usage: (tenant) => adminHref.usage(tenant),
  quotas: (tenant) => adminHref.quotas(tenant),
  tickets: (tenant) => adminHref.tickets(tenant),
  // Lot L01 : facturation du locataire (`/invoices`, `/transactions`, `/paymentmethods`).
  invoices: (tenant) => billingHref.invoices(tenant),
  transactions: (tenant) => billingHref.transactions(tenant),
  paymentMethods: (tenant) => billingHref.paymentMethods(tenant),
  // ADR 0089 : la grille de prix à la minute et la calculatrice (tout membre du locataire).
  pricing: (tenant) => billingHref.pricing(tenant),
  // Lot L08 : passerelle LLM et politiques d'agents, au niveau du locataire comme au contrat.
  llmGateway: (tenant) => aiHref.llm(tenant),
  agentPolicies: (tenant) => aiHref.policies(tenant),
  // ADR 0089 : l'abonnement au vCPU (self-hosted, administrateur de la plateforme ; la garde est dans ConsoleShell).
  subscription: (tenant) => adminHref.subscription(tenant),
};

/**
 * Section de projet d'une entrée (`jobs` → `/jobs`), ou `undefined` pour une entrée de l'organisation.
 * Sert au sélecteur de projet (changer de projet garde la section) et au test des portées de `nav.ts`.
 */
export const projectSectionOf = (id: NavItemId): ProjectSection | undefined => PROJECT_ITEMS[id];

/** Cible d'une entrée de navigation, ou `undefined` si l'écran n'existe pas encore. */
export function navTarget(
  tenantId: string,
  projectId: string | undefined,
  id: NavItemId,
): string | undefined {
  const section = PROJECT_ITEMS[id];
  if (section) {
    if (projectId) return projectHref(tenantId, projectId, section);
    return section === 'overview' ? `/${tenantId}/overview` : `/${tenantId}${PROJECT_SECTIONS[section]}`;
  }
  return TENANT_ITEMS[id]?.(tenantId);
}
