// SPDX-License-Identifier: Apache-2.0
/**
 * Addresses of the screens of lot **L5 — Administration and execution**, a single place (the screens
 * refer to each other: a quota opens a ticket, an instance type lists its
 * infrastructures, a workspace points to its instance type).
 *
 * Everything is at tenant level, as in the contract, except serving endpoints and the costs of a
 * project, carried by a project (`/projects/{id}/endpoints`, `GET /costs?for=project&project=`).
 */
const enc = encodeURIComponent;

/** Workspace types that have a navigation entry (and a list filtered to them). */
export const WORKSPACE_KINDS = ['jupyter', 'vscode', 'rstudio'] as const;
export type WorkspaceKind = (typeof WORKSPACE_KINDS)[number];

export const adminHref = {
  notifications: (tenant: string) => `/${tenant}/notifications`,

  usage: (tenant: string) => `/${tenant}/usage`,
  /** ADR 0089: the "Subscription" page (`self-hosted` installation, platform administrator). */
  subscription: (tenant: string) => `/${tenant}/subscription`,
  projectCosts: (tenant: string, projectId: string) => `/${tenant}/projects/${enc(projectId)}/costs`,

  quotas: (tenant: string) => `/${tenant}/resources/quotas`,
  quota: (tenant: string, key: string) => `/${tenant}/resources/quotas/${enc(key)}`,
  instanceTypes: (tenant: string) => `/${tenant}/resources/instance-types`,
  instanceType: (tenant: string, id: string) => `/${tenant}/resources/instance-types/${enc(id)}`,
  /** ADR 0120 (D4): the policy of managed store engines (platform administrator). */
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

  /** All workspaces; the navigation entries open the list of ONE type. */
  workspaces: (tenant: string) => `/${tenant}/workspaces`,
  workspacesOfKind: (tenant: string, kind: WorkspaceKind) => `/${tenant}/${kind}`,
  newWorkspace: (tenant: string) => `/${tenant}/workspaces/new`,
  workspace: (tenant: string, id: string) => `/${tenant}/workspaces/${enc(id)}`,

  endpoints: (tenant: string, projectId: string) => `/${tenant}/projects/${enc(projectId)}/endpoints`,
  newEndpoint: (tenant: string, projectId: string) => `/${tenant}/projects/${enc(projectId)}/endpoints/new`,
  endpoint: (tenant: string, projectId: string, id: string) =>
    `/${tenant}/projects/${enc(projectId)}/endpoints/${enc(id)}`,
};
