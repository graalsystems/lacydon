// SPDX-License-Identifier: Apache-2.0
/**
 * Current project — **in the URL**, always (`/$tenant/projects/$projectId/…`). This module only
 * remembers, on this workstation, the last project opened in each tenant, so that the navigation
 * entries outside a project (`/$tenant/overview`, `/$tenant/jobs`) know where to send.
 *
 * A per-reader convenience, hence `localStorage`: it may be missing (private browsing, blocked
 * storage, screenshot) and the screen must stay correct without it — hence the `try/catch` at each access.
 * It replaces `useCurrentProjectId`, which silently took the tenant's first project.
 */
const key = (tenantId: string) => `graal.project.${tenantId}`;

export function rememberProject(tenantId: string, projectId: string): void {
  try {
    window.localStorage.setItem(key(tenantId), projectId);
  } catch {
    // Storage unavailable: we will fall back to the first project of the list, visible in the URL.
  }
}

export function recallProject(tenantId: string): string | undefined {
  try {
    return window.localStorage.getItem(key(tenantId)) ?? undefined;
  } catch {
    return undefined;
  }
}

/** Sections that live under a project, and their path relative to `/$tenant/projects/$projectId`. */
export const PROJECT_SECTIONS = {
  overview: '',
  jobs: '/jobs',
  workflows: '/workflows',
  // Lot L3: experiments are carried by a project in the contract (`/projects/{id}/experiments`).
  experiments: '/experiments',
  // Lot L5: serving endpoints too (`/projects/{id}/endpoints`).
  endpoints: '/endpoints',
  // Orchestration (2026-10-10): a trigger is carried by a project (`/projects/{id}/triggers`).
  triggers: '/triggers',
  // Lot L08: gateway keys, documentation assistant, code assistant, agents.
  llmKeys: '/llm-keys',
  assistant: '/assistant',
  codeAssistant: '/code-assistant',
  agents: '/agents',
  // Lot L07: data connections too (`/projects/{id}/connections`).
  connections: '/connections',
  // ADR 0114, lot K2: Kerberos identities too (`/projects/{id}/kerberos-identities`).
  kerberosIdentities: '/kerberos-identities',
} as const;
export type ProjectSection = keyof typeof PROJECT_SECTIONS;

export const projectHref = (
  tenantId: string,
  projectId: string,
  section: ProjectSection = 'overview',
): string => `/${tenantId}/projects/${projectId}${PROJECT_SECTIONS[section]}`;

/**
 * Project to which an entry outside a project sends: the last opened one if it still exists, otherwise
 * the first of the list. It is never "implicit" for all that: the redirect writes it
 * into the URL, and the project selector of the top bar shows and changes it.
 */
export function pickProject(projectIds: string[], remembered: string | undefined): string | undefined {
  if (remembered && projectIds.includes(remembered)) return remembered;
  return projectIds[0];
}

/** Without an implicit choice: the last opened project, or the only one; otherwise `undefined` (must choose). */
export function rememberedOrOnlyProject(
  projectIds: readonly string[],
  remembered: string | undefined,
): string | undefined {
  if (remembered && projectIds.includes(remembered)) return remembered;
  return projectIds.length === 1 ? projectIds[0] : undefined;
}
