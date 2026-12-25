// SPDX-License-Identifier: Apache-2.0
import {
  ActivityIcon,
  ArchiveIcon,
  BadgeCheckIcon,
  BanknoteIcon,
  BlocksIcon,
  BookAIcon,
  BookOpenTextIcon,
  BotIcon,
  BoxIcon,
  BrainCircuitIcon,
  BrickWallIcon,
  CableIcon,
  CodeXmlIcon,
  CpuIcon,
  CreditCardIcon,
  DatabaseZapIcon,
  FileArchiveIcon,
  FileClockIcon,
  FlaskConicalIcon,
  FolderKanbanIcon,
  GaugeIcon,
  GitForkIcon,
  HomeIcon,
  KeyRoundIcon,
  KeySquareIcon,
  LibraryBigIcon,
  LifeBuoyIcon,
  LockKeyholeIcon,
  NetworkIcon,
  NotebookPenIcon,
  PackageIcon,
  PaletteIcon,
  PlayIcon,
  PlugIcon,
  RadioTowerIcon,
  ReceiptTextIcon,
  RouterIcon,
  ScrollTextIcon,
  ServerIcon,
  ShieldCheckIcon,
  ShieldEllipsisIcon,
  SigmaIcon,
  SlidersHorizontalIcon,
  SlidersVerticalIcon,
  SmartphoneIcon,
  SparklesIcon,
  SquareTerminalIcon,
  TagsIcon,
  TicketIcon,
  UsersIcon,
  VaultIcon,
  WorkflowIcon,
  ZapIcon,
  type LucideIcon,
} from 'lucide-react';
import type { ReactNode } from 'react';

/**
 * Two scopes (Vincent's feedback of 2026-11-04: "it is hard to see that we are in a project"):
 * `project` = the entries OF the open project (under `/$tenant/projects/$projectId/…`), headed by the
 * "Project" block of the sidebar; `organisation` = the tenant's ones, grouped under its name.
 * `nav-targets.test.ts` checks that an entry's scope tells the truth about its target.
 */
export type NavScope = 'project' | 'organisation';
export type NavGroupId =
  | 'project'
  | 'home'
  | 'build'
  | 'data'
  | 'workspaces'
  | 'ml'
  | 'ai'
  | 'execution'
  | 'settings'
  | 'account'
  | 'billing';
export type NavItemId =
  | 'overview'
  | 'activity'
  | 'projects'
  | 'jobs'
  | 'workflows'
  | 'triggers'
  | 'editor'
  | 'libraries'
  | 'buckets'
  | 'catalog'
  | 'glossary'
  | 'connections'
  | 'kerberosIdentities'
  | 'lineage'
  | 'sql'
  // ADR 0120: non-SQL managed stores (graph, vectors, search).
  | 'datastores'
  | 'streams'
  | 'jupyter'
  | 'vscode'
  | 'rstudio'
  | 'sessions'
  | 'experiments'
  | 'models'
  | 'endpoints'
  | 'infrastructures'
  | 'instanceTypes'
  // ADR 0120 (decision D4): the store engine policy, platform administrator only.
  | 'datastoreEngines'
  | 'runtimes'
  | 'devices'
  | 'bridges'
  | 'members'
  | 'roles'
  | 'tokens'
  | 'secrets'
  | 'secretStore'
  | 'kerberos'
  | 'firewall'
  | 'auditTrail'
  | 'audit'
  | 'branding'
  | 'mfa'
  | 'usage'
  | 'quotas'
  | 'tickets'
  | 'invoices'
  | 'transactions'
  | 'paymentMethods'
  | 'subscription'
  | 'pricing'
  // Lot L08 — governed agents and sovereign AI.
  | 'llmGateway'
  | 'llmKeys'
  | 'assistant'
  | 'codeAssistant'
  | 'agents'
  | 'agentPolicies';

/**
 * `permission`: permission on the TENANT without which the entry is hidden (`Can mode="hide"` set by
 * `AppSidebar` when the shell provides `guard`) — the screen keeps its "access
 * denied" state anyway. Project entries are not guarded here: their permissions apply to the project.
 */
export type NavItem = {
  id: NavItemId;
  icon: LucideIcon;
  agent?: boolean;
  permission?: string;
  /**
   * ADR 0089: `self-hosted-platform` = the entry only exists for the PLATFORM administrator of a
   * `self-hosted` installation ("Subscription" page) — decided by the `ConsoleShell` guard, like `permission`.
   * ADR 0120: `platform` = the entry only exists for the PLATFORM administrator (store engine
   * policy), whatever the billing mode.
   */
  scope?: 'self-hosted-platform' | 'platform';
};
/** The groups an add-on module can add an entry to: those of the organisation. */
export type ContributedNavGroupId = Exclude<NavGroupId, 'project'>;

/**
 * An entry brought by an add-on module (`src/modules`), already filtered on what the server offers,
 * translated and routed. Not a `NavItem`: `NavItemId` stays the closed list of the core.
 */
export type ContributedNavEntry = {
  key: string;
  group: ContributedNavGroupId;
  icon: LucideIcon;
  label: string;
  href: string;
  active: boolean;
  /** Hides the entry from who lacks its permission. */
  gate: (node: ReactNode) => ReactNode;
};

/** `labelled: false`: the group has no label of its own — the header of its scope stands for it. */
export type NavGroup = { id: NavGroupId; scope: NavScope; labelled?: false; items: NavItem[] };

/**
 * Main navigation. Every entry has a screen since lot L5 (2026-09-28): `navTarget`
 * (`features/shell/nav-targets.ts`) returns a target for ALL, and `nav-targets.test.ts` checks it
 * by walking this array — an entry added without a screen makes vitest fail.
 */
export const NAV_GROUPS: NavGroup[] = [
  {
    // The open project: its overview, then what it carries in the contract (`/projects/{id}/…`).
    id: 'project',
    scope: 'project',
    labelled: false,
    items: [
      { id: 'overview', icon: HomeIcon },
      { id: 'jobs', icon: PlayIcon },
      { id: 'workflows', icon: WorkflowIcon },
      // Orchestration (2026-10-10): event triggers, carried by a project (`/projects/{id}/triggers`).
      { id: 'triggers', icon: ZapIcon },
      // Lot L07: data connections of a project (databases, SFTP, APIs, HDFS, buckets).
      { id: 'connections', icon: PlugIcon },
      // ADR 0114, lot K2: the Kerberos identities of a project (`/projects/{id}/kerberos-identities`).
      { id: 'kerberosIdentities', icon: KeyRoundIcon },
      { id: 'experiments', icon: FlaskConicalIcon },
      // Lot L5: serving endpoints, carried by a project (`/projects/{id}/endpoints`).
      { id: 'endpoints', icon: BrainCircuitIcon },
      // Lot L08 (ADR 0080): document assistant, code assistant, agents and keys under the project.
      { id: 'assistant', icon: BookOpenTextIcon, agent: true },
      { id: 'codeAssistant', icon: SquareTerminalIcon, agent: true },
      { id: 'agents', icon: BotIcon, agent: true },
      { id: 'llmKeys', icon: KeySquareIcon, agent: true },
    ],
  },
  {
    // The organization: first the list of its projects and its activity, without a group label.
    id: 'home',
    scope: 'organisation',
    labelled: false,
    items: [
      { id: 'projects', icon: FolderKanbanIcon },
      { id: 'activity', icon: ActivityIcon },
    ],
  },
  {
    // The low-code editor and the libraries (wheels, requirements, JARs) are at tenant level.
    id: 'build',
    scope: 'organisation',
    items: [
      { id: 'editor', icon: BlocksIcon },
      { id: 'libraries', icon: FileArchiveIcon },
    ],
  },
  {
    id: 'data',
    scope: 'organisation',
    items: [
      { id: 'buckets', icon: ArchiveIcon },
      { id: 'catalog', icon: LibraryBigIcon },
      // Catalog governance (2026-10-19): the tenant's business glossary (`/glossary/terms`).
      { id: 'glossary', icon: BookAIcon },
      // Lot L07: lineage, at tenant level (connections are under the project).
      { id: 'lineage', icon: GitForkIcon },
      { id: 'sql', icon: DatabaseZapIcon },
      // ADR 0120: non-SQL managed stores (Neo4j, Qdrant, Milvus, OpenSearch).
      { id: 'datastores', icon: NetworkIcon },
      // Lot L5: event streams (Kafka topics), at tenant level as in the contract.
      { id: 'streams', icon: RadioTowerIcon },
    ],
  },
  {
    id: 'workspaces',
    scope: 'organisation',
    items: [
      { id: 'jupyter', icon: NotebookPenIcon },
      { id: 'vscode', icon: CodeXmlIcon },
      // Lot L5: RStudio and IRkernel (C13 review).
      { id: 'rstudio', icon: SigmaIcon },
      // Lot L02: interactive Python sessions (a kernel relayed by graal-api, ADR 0042 §5).
      { id: 'sessions', icon: SquareTerminalIcon },
    ],
  },
  {
    // The model registry is at tenant level (`/models`); experiments and endpoints, under the project.
    id: 'ml',
    scope: 'organisation',
    items: [{ id: 'models', icon: BoxIcon }],
  },
  {
    // Lot L08 (ADR 0080): LLM gateway and policies at tenant level; keys, document
    // assistant, code assistant and agents (live feed, approvals) under the project.
    id: 'ai',
    scope: 'organisation',
    items: [
      { id: 'llmGateway', icon: SparklesIcon, agent: true, permission: '/llm/admin' },
      { id: 'agentPolicies', icon: ShieldEllipsisIcon, agent: true, permission: '/agent/read' },
    ],
  },
  {
    // Lot L5: where and with what jobs, workspaces and endpoints run.
    id: 'execution',
    scope: 'organisation',
    items: [
      { id: 'infrastructures', icon: ServerIcon },
      { id: 'instanceTypes', icon: CpuIcon },
      // ADR 0120 (D4): replication bounds per engine, default and per-tenant override.
      { id: 'datastoreEngines', icon: SlidersVerticalIcon, scope: 'platform' },
      { id: 'runtimes', icon: PackageIcon },
      { id: 'devices', icon: RouterIcon },
      { id: 'bridges', icon: CableIcon },
    ],
  },
  {
    id: 'settings',
    scope: 'organisation',
    items: [
      { id: 'members', icon: UsersIcon },
      { id: 'roles', icon: ShieldCheckIcon },
      { id: 'tokens', icon: KeyRoundIcon, agent: true },
      // Lot L4: sensitive values read by jobs (`unseal.properties`), never shown again.
      { id: 'secrets', icon: LockKeyholeIcon },
      // ADR 0095: where secret values live — in the database (default) or in the vault chosen by the customer.
      { id: 'secretStore', icon: VaultIcon, permission: '/tenant/admin' },
      // ADR 0114 (KG2e): the tenant's managed Kerberos KDC, its principals, members' tickets through SSO.
      { id: 'kerberos', icon: TicketIcon, permission: '/tenant/admin' },
      // Lot L5: the tenant's network access rules.
      { id: 'firewall', icon: BrickWallIcon },
      // R2.4: the audit log of ACTIONS (human and agent), then the sign-ins.
      { id: 'auditTrail', icon: FileClockIcon },
      { id: 'audit', icon: ScrollTextIcon },
      // F9.11: name, logo, primary color and login theme of the tenant.
      { id: 'branding', icon: PaletteIcon },
      // F8.8: two-factor authentication imposed on administrators or on everyone, in the tenant realm.
      { id: 'mfa', icon: SmartphoneIcon },
    ],
  },
  {
    // Lot L5: what the tenant consumes, its limits, and support.
    id: 'account',
    scope: 'organisation',
    items: [
      { id: 'usage', icon: GaugeIcon },
      { id: 'quotas', icon: SlidersHorizontalIcon },
      { id: 'tickets', icon: LifeBuoyIcon },
    ],
  },
  {
    // Lot L01 (2026-10-10): the tenant's invoices, transactions and payment methods, at tenant
    // level as in the contract. Reading and writing require `/tenant/admin` (except "Pricing", ADR 0089).
    id: 'billing',
    scope: 'organisation',
    items: [
      // ADR 0089 (workstream 5): the per-vCPU subscription of a self-hosted installation.
      // ADR 0089: the grid and the calculator — any tenant member, in both modes.
      { id: 'pricing', icon: TagsIcon },
      { id: 'subscription', icon: BadgeCheckIcon, scope: 'self-hosted-platform' },
      { id: 'invoices', icon: ReceiptTextIcon },
      { id: 'transactions', icon: BanknoteIcon },
      { id: 'paymentMethods', icon: CreditCardIcon },
    ],
  },
];

/** The groups of a scope, in the order of `NAV_GROUPS` (sidebar and ⌘K palette). */
export const navGroupsOf = (scope: NavScope): NavGroup[] =>
  NAV_GROUPS.filter((group) => group.scope === scope);
