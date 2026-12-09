// SPDX-License-Identifier: Apache-2.0
/**
 * Projet courant — **dans l'URL**, toujours (`/$tenant/projects/$projectId/…`). Ce module ne fait
 * que retenir, sur ce poste, le dernier projet ouvert dans chaque tenant, pour que les entrées
 * de navigation hors projet (`/$tenant/overview`, `/$tenant/jobs`) sachent où renvoyer.
 *
 * Commodité par lecteur, donc `localStorage` : elle peut manquer (navigation privée, stockage
 * bloqué, capture) et l'écran doit rester juste sans elle — d'où le `try/catch` à chaque accès.
 * Elle remplace `useCurrentProjectId`, qui prenait en silence le premier projet du tenant.
 */
const key = (tenantId: string) => `graal.project.${tenantId}`;

export function rememberProject(tenantId: string, projectId: string): void {
  try {
    window.localStorage.setItem(key(tenantId), projectId);
  } catch {
    // Stockage indisponible : on retombera sur le premier projet de la liste, visible dans l'URL.
  }
}

export function recallProject(tenantId: string): string | undefined {
  try {
    return window.localStorage.getItem(key(tenantId)) ?? undefined;
  } catch {
    return undefined;
  }
}

/** Sections qui vivent sous un projet, et leur chemin relatif à `/$tenant/projects/$projectId`. */
export const PROJECT_SECTIONS = {
  overview: '',
  jobs: '/jobs',
  workflows: '/workflows',
  // Lot L3 : les expériences sont portées par un projet au contrat (`/projects/{id}/experiments`).
  experiments: '/experiments',
  // Lot L5 : les endpoints de serving aussi (`/projects/{id}/endpoints`).
  endpoints: '/endpoints',
  // Orchestration (2026-10-10) : un déclencheur est porté par un projet (`/projects/{id}/triggers`).
  triggers: '/triggers',
  // Lot L08 : clés de la passerelle, assistant documentaire, assistant de code, agents.
  llmKeys: '/llm-keys',
  assistant: '/assistant',
  codeAssistant: '/code-assistant',
  agents: '/agents',
  // Lot L07 : les connexions de données aussi (`/projects/{id}/connections`).
  connections: '/connections',
  // ADR 0114, lot K2 : les identités Kerberos aussi (`/projects/{id}/kerberos-identities`).
  kerberosIdentities: '/kerberos-identities',
} as const;
export type ProjectSection = keyof typeof PROJECT_SECTIONS;

export const projectHref = (
  tenantId: string,
  projectId: string,
  section: ProjectSection = 'overview',
): string => `/${tenantId}/projects/${projectId}${PROJECT_SECTIONS[section]}`;

/**
 * Projet vers lequel une entrée hors projet renvoie : le dernier ouvert s'il existe encore, sinon
 * le premier de la liste. Il n'est jamais « implicite » pour autant : la redirection l'écrit
 * dans l'URL, et le sélecteur de projet de la barre supérieure le montre et le change.
 */
export function pickProject(projectIds: string[], remembered: string | undefined): string | undefined {
  if (remembered && projectIds.includes(remembered)) return remembered;
  return projectIds[0];
}

/** Sans choix implicite : le dernier projet ouvert, ou le seul ; sinon `undefined` (il faut choisir). */
export function rememberedOrOnlyProject(
  projectIds: readonly string[],
  remembered: string | undefined,
): string | undefined {
  if (remembered && projectIds.includes(remembered)) return remembered;
  return projectIds.length === 1 ? projectIds[0] : undefined;
}
