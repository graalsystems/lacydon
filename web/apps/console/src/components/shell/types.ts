// SPDX-License-Identifier: Apache-2.0
import type { ReactNode } from 'react';
import type { RunStatus } from '@/components/patterns/status-badge';

export type Tenant = { id: string; name: string; realm: string };

export type CurrentUser = { name: string; email: string; initials: string };

export type NotificationKind = 'success' | 'failure' | 'agent' | 'warning' | 'info';
export type AppNotification = {
  id: string;
  kind: NotificationKind;
  title: string;
  detail: string;
  at: string;
  unread: boolean;
  /** Path of a console page inside the organization, already checked. */
  link?: string;
  /** The organization it was written in, where its link opens. */
  tenantId?: string;
  /** Who sent it, as the server says. Absent: the platform wrote it. */
  sender?: { name: string; application: boolean };
};

export const MCP_TOOLS = [
  'create_job',
  'run_job',
  'get_run_logs',
  'schedule_job',
  'list_jobs',
  'get_costs',
  'upload_code',
] as const;
export type McpTool = (typeof MCP_TOOLS)[number];

export type AgentConnection = {
  id: string;
  name: string;
  client: string;
  owner: string;
  tokenHint: string;
  scopes: ('read' | 'write')[];
  lastSeenAt: string;
  online: boolean;
};

export type AgentEvent = {
  id: string;
  agent: string;
  tool: McpTool;
  target: string;
  at: string;
  status?: RunStatus;
};

/**
 * A breadcrumb level. `label` accepts a node: the last level of a detail page is the
 * NAME of the object, resolved by `EntityName` (`features/references/`), never its raw id.
 */
export type Crumb = {
  label: ReactNode;
  mono?: boolean;
  /** Address of the step, for the "…" menu of a folded path; absent on the current page. */
  href?: string;
};

/** A project as the top bar selector shows it. */
export type ProjectChoice = {
  id: string;
  name: string;
  /** Project color (contract `badge`, tone name from `lib/project-colors.ts`): chip of the "Project" block. */
  badge?: string | undefined;
};

/**
 * Tenant projects and open project. Set by the shell on EVERY route: `current` only exists
 * under `/$tenant/projects/$projectId/…`. The top bar only shows its selector with `current`;
 * the sidebar "Project" block shows either state (project open, or to be chosen).
 */
export type ProjectSwitch = {
  current?: ProjectChoice | undefined;
  /**
   * Outside a project: the last project opened on this workstation (or the only one), which the
   * "Project" block offers to resume.
   */
  resume?: (ProjectChoice & { href: string }) | undefined;
  projects: ProjectChoice[];
  onSelect: (project: ProjectChoice) => void;
  onShowAll: () => void;
};
