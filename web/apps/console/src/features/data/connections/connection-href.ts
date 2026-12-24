// SPDX-License-Identifier: Apache-2.0
/** Addresses of the data connection screens (lot L07), under the project as in the contract. */
const enc = encodeURIComponent;

export const connectionHref = {
  connections: (tenant: string, projectId: string) => `/${tenant}/projects/${enc(projectId)}/connections`,
  newConnection: (tenant: string, projectId: string) =>
    `/${tenant}/projects/${enc(projectId)}/connections/new`,
  connection: (tenant: string, projectId: string, id: string) =>
    `/${tenant}/projects/${enc(projectId)}/connections/${enc(id)}`,
};
