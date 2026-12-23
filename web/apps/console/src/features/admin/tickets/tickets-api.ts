// SPDX-License-Identifier: Apache-2.0
import { apiFetch, type JsonPatchOperation } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * Support (lot L5) — `ticket` tag: list, creation, detail, closing (`PATCH /status`),
 * deletion. TODO generated client: local typed calls as long as C7 has not regenerated `@graal/api`.
 *
 * Three kinds of ticket in the contract (discriminant `details.type`): `issue` (an incident), `quota`
 * (raising a limit, opened from the screen of a quota) and `subscription` (subscription to an
 * offer: requires a challenge and a means of payment, `TicketManager#createTicket` — outside the console).
 * `POST /tickets/{id}/actions` only executes the approval of a subscription (`ActionManager`): the
 * console does not call it.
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
