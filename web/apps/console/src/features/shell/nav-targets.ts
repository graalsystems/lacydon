// SPDX-License-Identifier: Apache-2.0
import type { NavItemId } from '@/components/shell/nav';
import { adminHref } from '@/features/admin/admin-href';
import { aiHref } from '@/features/ai/ai-href';
import { billingHref } from '@/features/billing/billing-href';
import { PROJECT_SECTIONS, projectHref, type ProjectSection } from './current-project';

/**
 * Targets of the navigation entries (sidebar and ⌘K palette) — a single place, tested
 * (`nav-targets.test.ts`). The entries of `PROJECT_ITEMS` live under a project ("Project" block of the
 * sidebar, `project` scope of `nav.ts`); the others are at tenant level. Since lot L5, ALL entries of
 * `nav.ts` have a target: the test walks `NAV_GROUPS` and fails on an inert entry.
 */
const PROJECT_ITEMS: Partial<Record<NavItemId, ProjectSection>> = {
  overview: 'overview',
  jobs: 'jobs',
  workflows: 'workflows',
  // ML (lot L3): an experiment belongs to a project (`/projects/{id}/experiments`).
  experiments: 'experiments',
  // Serving (lot L5): an endpoint belongs to a project (`/projects/{id}/endpoints`).
  endpoints: 'endpoints',
  // Orchestration (2026-10-10): the event triggers of a project.
  triggers: 'triggers',
  // Lot L08: everything that consumes a project's budget or carries its `project_id`.
  llmKeys: 'llmKeys',
  assistant: 'assistant',
  codeAssistant: 'codeAssistant',
  agents: 'agents',
  // Data connections (lot L07): a connection belongs to a project (`/projects/{id}/connections`).
  connections: 'connections',
  // ADR 0114, lot K2: a Kerberos identity belongs to a project (`/projects/{id}/kerberos-identities`).
  kerberosIdentities: 'kerberosIdentities',
};

const TENANT_ITEMS: Partial<Record<NavItemId, (tenant: string) => string>> = {
  projects: (tenant) => `/${tenant}/projects`,
  // The low-code editor is at tenant level (graphs are not carried by a project
  // in the contract).
  editor: (tenant) => `/${tenant}/editor`,
  // Data (lot L2): buckets and explorer, catalog, SQL warehouses. At tenant level, as in
  // the contract (`/buckets`, `/layers`, `/datawarehouses` are not carried by a project).
  buckets: (tenant) => `/${tenant}/buckets`,
  catalog: (tenant) => `/${tenant}/catalog`,
  // Business glossary (2026-10-19), at tenant level as in the contract (`/glossary/terms`).
  glossary: (tenant) => `/${tenant}/glossary`,
  sql: (tenant) => `/${tenant}/sql`,
  // ADR 0120: non-SQL managed stores, at tenant level as in the contract (`/datastores`).
  datastores: (tenant) => `/${tenant}/datastores`,
  // Lineage (lot L07): at tenant level, as in the contract (`/lineage/*` is not carried by a project).
  lineage: (tenant) => `/${tenant}/lineage`,
  // ML (lot L3): the model registry is at tenant level, as in the contract (`/models`).
  models: (tenant) => `/${tenant}/models`,
  // Governance (act 7b): roles and assignments, audit log.
  roles: (tenant) => `/${tenant}/roles`,
  audit: (tenant) => `/${tenant}/audit`,
  auditTrail: (tenant) => `/${tenant}/audit-trail`,
  branding: (tenant) => `/${tenant}/branding`,
  mfa: (tenant) => `/${tenant}/mfa`,
  // Access (lot L4), at tenant level as in the contract: organization members (users,
  // from where one reaches groups and identity providers), agent and API tokens, secrets,
  // libraries. The members of ONE project live under the project (`/projects/{id}/members`), reached
  // from its overview.
  members: (tenant) => `/${tenant}/members`,
  tokens: (tenant) => `/${tenant}/tokens`,
  secrets: (tenant) => `/${tenant}/secrets`,
  // ADR 0095: the tenant's secret vault (tenant administration).
  secretStore: (tenant) => `/${tenant}/secret-store`,
  // ADR 0114 (KG2e): the managed Kerberos KDC (tenant administration).
  kerberos: (tenant) => `/${tenant}/kerberos`,
  libraries: (tenant) => `/${tenant}/libraries`,
  // Lot L5 (administration and execution), at tenant level as in the contract. "Activity" is the
  // full notifications page; Jupyter, VS Code and RStudio open the list of workspaces
  // of THAT type.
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
  // Lot L01: tenant billing (`/invoices`, `/transactions`, `/paymentmethods`).
  invoices: (tenant) => billingHref.invoices(tenant),
  transactions: (tenant) => billingHref.transactions(tenant),
  paymentMethods: (tenant) => billingHref.paymentMethods(tenant),
  // ADR 0089: the per-minute price list and the calculator (every tenant member).
  pricing: (tenant) => billingHref.pricing(tenant),
  // Lot L08: LLM gateway and agent policies, at tenant level as in the contract.
  llmGateway: (tenant) => aiHref.llm(tenant),
  agentPolicies: (tenant) => aiHref.policies(tenant),
  // ADR 0089: the vCPU subscription (self-hosted, platform administrator; the guard is in ConsoleShell).
  subscription: (tenant) => adminHref.subscription(tenant),
};

/**
 * Project section of an entry (`jobs` → `/jobs`), or `undefined` for an organization entry.
 * Used by the project selector (changing project keeps the section) and by the test of the `nav.ts` scopes.
 */
export const projectSectionOf = (id: NavItemId): ProjectSection | undefined => PROJECT_ITEMS[id];

/** Target of a navigation entry, or `undefined` if the screen does not exist yet. */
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
