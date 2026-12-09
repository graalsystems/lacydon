// SPDX-License-Identifier: Apache-2.0
import type { ReactNode } from 'react';
import type { RunStatus } from '@/components/patterns/status-badge';

export type Tenant = { id: string; name: string; realm: string };

export type CurrentUser = { name: string; email: string; initials: string };

export type NotificationKind = 'success' | 'failure' | 'agent' | 'warning';
export type AppNotification = {
  id: string;
  kind: NotificationKind;
  title: string;
  detail: string;
  at: string;
  unread: boolean;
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
 * Un niveau du fil d'Ariane. `label` accepte un nœud : le dernier niveau d'une page de détail est le
 * NOM de l'objet, résolu par `EntityName` (`features/references/`), jamais son identifiant brut.
 */
export type Crumb = { label: ReactNode; mono?: boolean };

/** Un projet tel que le sélecteur de la barre supérieure le montre. */
export type ProjectChoice = {
  id: string;
  name: string;
  /** Couleur du projet (`badge` du contrat, nom de ton de `lib/project-colors.ts`) : pastille du bloc « Projet ». */
  badge?: string | undefined;
};

/**
 * Projets du locataire et projet ouvert. Posé par la coquille sur TOUTE route : `current` n'existe que
 * sous `/$tenant/projects/$projectId/…`. La barre supérieure n'affiche son sélecteur qu'avec `current` ;
 * le bloc « Projet » de la barre latérale montre l'un ou l'autre état (projet ouvert, ou à choisir).
 */
export type ProjectSwitch = {
  current?: ProjectChoice | undefined;
  /** Hors projet : le dernier projet ouvert sur ce poste (ou le seul), que le bloc « Projet » propose de reprendre. */
  resume?: (ProjectChoice & { href: string }) | undefined;
  projects: ProjectChoice[];
  onSelect: (project: ProjectChoice) => void;
  onShowAll: () => void;
};
