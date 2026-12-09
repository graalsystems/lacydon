// SPDX-License-Identifier: Apache-2.0
import { apiFetch, type JsonPatchOperation } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * Support (lot L5) — tag `ticket` : liste, création, détail, clôture (`PATCH /status`),
 * suppression. TODO client généré : appels typés locaux tant que C7 n'a pas régénéré `@graal/api`.
 *
 * Trois sortes de ticket au contrat (discriminant `details.type`) : `issue` (un incident), `quota`
 * (relever une limite, ouvert depuis l'écran d'un quota) et `subscription` (souscription d'une
 * offre : exige un défi et un moyen de paiement, `TicketManager#createTicket` — hors console).
 * `POST /tickets/{id}/actions` n'exécute QUE l'approbation d'un abonnement (`ActionManager`) : la
 * console ne l'appelle pas.
 */
export const TICKET_SEVERITIES = ['p1_minimal', 'p2_moderate', 'p3_critical'] as const;
export type TicketSeverity = (typeof TICKET_SEVERITIES)[number];

export type ContractTicketDetails =
  | { type: 'issue'; severity?: TicketSeverity; resource_type?: string; resource_id?: string }
  | { type: 'quota'; scope?: string; new_value?: number }
  | { type: 'subscription'; [key: string]: unknown };

export type ContractTicket = {
  id?: string;
  tenant_id?: string;
  status?: 'OPEN' | 'CLOSED';
  title?: string;
  description?: string;
  details?: ContractTicketDetails;
  created?: string;
  updated?: string;
  metadata?: Record<string, unknown>;
};

export type TicketInput = { title: string; description?: string; details: ContractTicketDetails };

const enc = encodeURIComponent;

export const listTickets = (signal?: AbortSignal) =>
  apiFetch<ContractTicket[]>({ url: '/tickets', method: 'GET', signal });

export const getTicket = (ticketId: string, signal?: AbortSignal) =>
  apiFetch<ContractTicket>({ url: `/tickets/${enc(ticketId)}`, method: 'GET', signal });

export const createTicket = (input: TicketInput) =>
  apiFetch<ContractTicket>({ url: '/tickets', method: 'POST', data: input, resource: 'ticket' });

export const patchTicket = (ticketId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractTicket>({ url: `/tickets/${enc(ticketId)}`, method: 'PATCH', data: operations });

export const deleteTicket = (ticketId: string) =>
  apiFetch<void>({ url: `/tickets/${enc(ticketId)}`, method: 'DELETE' });

export const ticketKeys = {
  tickets: (tenant: string) => [tenant, 'tickets'] as const,
  ticket: (tenant: string, id: string) => [tenant, 'ticket', id] as const,
};

export const ticketsQuery = (tenant: string) =>
  queryOptions({ queryKey: ticketKeys.tickets(tenant), queryFn: ({ signal }) => listTickets(signal) });

export const ticketQuery = (tenant: string, id: string) =>
  queryOptions({ queryKey: ticketKeys.ticket(tenant, id), queryFn: ({ signal }) => getTicket(id, signal) });
