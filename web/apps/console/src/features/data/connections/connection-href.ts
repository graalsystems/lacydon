// SPDX-License-Identifier: Apache-2.0
/** Adresses des écrans des connexions de données (lot L07), sous le projet comme au contrat. */
const enc = encodeURIComponent;

export const connectionHref = {
  connections: (tenant: string, projectId: string) => `/${tenant}/projects/${enc(projectId)}/connections`,
  newConnection: (tenant: string, projectId: string) =>
    `/${tenant}/projects/${enc(projectId)}/connections/new`,
  connection: (tenant: string, projectId: string, id: string) =>
    `/${tenant}/projects/${enc(projectId)}/connections/${enc(id)}`,
};
