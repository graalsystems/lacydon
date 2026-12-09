// SPDX-License-Identifier: Apache-2.0
/**
 * Adresses des écrans du lot **L5 — Administration et exécution**, un seul endroit (les écrans se
 * renvoient les uns aux autres : un quota ouvre un ticket, un type d'instance liste ses
 * infrastructures, un espace de travail pointe sur son type d'instance).
 *
 * Tout est au niveau du tenant, comme au contrat, sauf les endpoints de serving et les coûts d'un
 * projet, portés par un projet (`/projects/{id}/endpoints`, `GET /costs?for=project&project=`).
 */
const enc = encodeURIComponent;

/** Types d'espace de travail qui ont une entrée de navigation (et une liste filtrée à eux). */
export const WORKSPACE_KINDS = ['jupyter', 'vscode', 'rstudio'] as const;
export type WorkspaceKind = (typeof WORKSPACE_KINDS)[number];

export const adminHref = {
  notifications: (tenant: string) => `/${tenant}/notifications`,

  usage: (tenant: string) => `/${tenant}/usage`,
  /** ADR 0089 : la page « Abonnement » (installation `self-hosted`, administrateur de la plateforme). */
  subscription: (tenant: string) => `/${tenant}/subscription`,
  projectCosts: (tenant: string, projectId: string) => `/${tenant}/projects/${enc(projectId)}/costs`,

  quotas: (tenant: string) => `/${tenant}/resources/quotas`,
  quota: (tenant: string, key: string) => `/${tenant}/resources/quotas/${enc(key)}`,
  instanceTypes: (tenant: string) => `/${tenant}/resources/instance-types`,
  instanceType: (tenant: string, id: string) => `/${tenant}/resources/instance-types/${enc(id)}`,
  /** ADR 0120 (D4) : la politique des moteurs de magasins gérés (administrateur de la plateforme). */
  datastoreEngines: (tenant: string) => `/${tenant}/resources/datastore-engines`,
  datastoreEngine: (tenant: string, engine: string) =>
    `/${tenant}/resources/datastore-engines/${enc(engine)}`,
  infrastructures: (tenant: string) => `/${tenant}/resources/infrastructures`,
  newInfrastructure: (tenant: string) => `/${tenant}/resources/infrastructures/new`,
  infrastructure: (tenant: string, id: string) => `/${tenant}/resources/infrastructures/${enc(id)}`,
  devices: (tenant: string) => `/${tenant}/resources/devices`,
  enrollDevice: (tenant: string) => `/${tenant}/resources/devices/enroll`,
  device: (tenant: string, id: string) => `/${tenant}/resources/devices/${enc(id)}`,

  runtimes: (tenant: string) => `/${tenant}/runtimes`,
  newRuntime: (tenant: string) => `/${tenant}/runtimes/new`,
  runtime: (tenant: string, id: string) => `/${tenant}/runtimes/${enc(id)}`,
  runtimeVersion: (tenant: string, runtimeId: string, versionId: string) =>
    `/${tenant}/runtimes/${enc(runtimeId)}/versions/${enc(versionId)}`,
  newRuntimeVersion: (tenant: string, runtimeId: string) =>
    `/${tenant}/runtimes/${enc(runtimeId)}/versions/new`,
  newRuntimeBuild: (tenant: string, runtimeId: string) => `/${tenant}/runtimes/${enc(runtimeId)}/builds/new`,
  runtimeBuild: (tenant: string, runtimeId: string, buildId: string) =>
    `/${tenant}/runtimes/${enc(runtimeId)}/builds/${enc(buildId)}`,

  tickets: (tenant: string) => `/${tenant}/support`,
  newTicket: (tenant: string) => `/${tenant}/support/new`,
  ticket: (tenant: string, id: string) => `/${tenant}/support/${enc(id)}`,

  firewall: (tenant: string) => `/${tenant}/firewall`,
  newFirewallRule: (tenant: string) => `/${tenant}/firewall/new`,
  firewallRule: (tenant: string, id: string) => `/${tenant}/firewall/${enc(id)}`,

  bridges: (tenant: string) => `/${tenant}/bridges`,
  newBridge: (tenant: string) => `/${tenant}/bridges/new`,
  bridge: (tenant: string, id: string) => `/${tenant}/bridges/${enc(id)}`,

  streams: (tenant: string) => `/${tenant}/streams`,
  newStream: (tenant: string) => `/${tenant}/streams/new`,
  stream: (tenant: string, id: string) => `/${tenant}/streams/${enc(id)}`,

  /** Tous les espaces de travail ; les entrées de navigation ouvrent la liste d'UN type. */
  workspaces: (tenant: string) => `/${tenant}/workspaces`,
  workspacesOfKind: (tenant: string, kind: WorkspaceKind) => `/${tenant}/${kind}`,
  newWorkspace: (tenant: string) => `/${tenant}/workspaces/new`,
  workspace: (tenant: string, id: string) => `/${tenant}/workspaces/${enc(id)}`,

  endpoints: (tenant: string, projectId: string) => `/${tenant}/projects/${enc(projectId)}/endpoints`,
  newEndpoint: (tenant: string, projectId: string) => `/${tenant}/projects/${enc(projectId)}/endpoints/new`,
  endpoint: (tenant: string, projectId: string, id: string) =>
    `/${tenant}/projects/${enc(projectId)}/endpoints/${enc(id)}`,
};
