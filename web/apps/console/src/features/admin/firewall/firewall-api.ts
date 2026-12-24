// SPDX-License-Identifier: Apache-2.0
import { apiFetch, type JsonPatchOperation } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * Firewall (lot L5) — `firewall` / `firewall rules` tags: tenant access rules and check
 * of an address. TODO generated client: local typed calls as long as C7 has not regenerated `@graal/api`.
 *
 * What the backend really does (reading of `firewall/`, 27/09 review):
 *   - reading and writing require `/tenant/admin` on the backend side, and the rule is validated (direction,
 *     protocol, ports, IPv4 CIDR) since 2026-10-06 (`FirewallRuleValidation`);
 *   - nothing APPLIES the INBOUND rules to traffic (porting README #20); the outbound ones feed
 *     the NetworkPolicy of runs;
 *   - `checkAccessByIp` normalizes the direction since 2026-10-06 (`fix/firewall-checkip`): an inbound
 *     rule whose source contains the address allows it; a host name returns 400.
 */
export const FIREWALL_TYPES = ['ingress', 'egress'] as const;
export type FirewallType = (typeof FIREWALL_TYPES)[number];

export type ContractFirewallRule = {
  id?: string;
  description?: string;
  created?: string;
  updated?: string;
  type?: FirewallType;
  protocol?: string;
  ports?: string;
  source?: string;
  target?: string;
  metadata?: Record<string, unknown>;
};

export type FirewallRuleInput = {
  type: FirewallType;
  protocol: string;
  ports: string;
  source: string;
  target: string;
  description?: string;
};

const enc = encodeURIComponent;

export const listFirewallRules = (signal?: AbortSignal) =>
  apiFetch<ContractFirewallRule[]>({ url: '/firewall/rules', method: 'GET', signal });

export const getFirewallRule = (ruleId: string, signal?: AbortSignal) =>
  apiFetch<ContractFirewallRule>({ url: `/firewall/rules/${enc(ruleId)}`, method: 'GET', signal });

/** Media type `application/vnd.graal.systems.v1.firewall.rule+json`, required by the router. */
export const createFirewallRule = (input: FirewallRuleInput) =>
  apiFetch<ContractFirewallRule>({
    url: '/firewall/rules',
    method: 'POST',
    data: input,
    resource: 'firewall.rule',
  });

export const patchFirewallRule = (ruleId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractFirewallRule>({
    url: `/firewall/rules/${enc(ruleId)}`,
    method: 'PATCH',
    data: operations,
  });

export const deleteFirewallRule = (ruleId: string) =>
  apiFetch<void>({ url: `/firewall/rules/${enc(ruleId)}`, method: 'DELETE' });

/** `GET /firewall/rules/check/{ip}` → `FirewallCheckStatus` (`granted`). */
export const checkFirewallAccess = (ip: string) =>
  apiFetch<{ granted?: boolean }>({ url: `/firewall/rules/check/${enc(ip)}`, method: 'GET' });

// --- outbound flows opened by connections (2026-11-06) --------------------------------------

/**
 * `ConnectionEgressDestination`: `host` (host:port outside the cluster), `cluster` (namespace:port), `fqdn`
 * (exact name, 443), `pinned`.
 */
export type EgressDestination = {
  kind?: 'host' | 'cluster' | 'fqdn' | 'pinned' | string;
  host?: string;
  namespace?: string;
  port?: number;
  /** `pinned`: the address pinned behind the name. */
  address?: string;
};

export type EgressJobUse = {
  job_id?: string;
  job_name?: string;
  /** Cited in `options.connections`. */
  cited?: boolean;
  /** Roles of the bindings (`options.connection_bindings`, ADR 0109): `source`, `destination`. */
  bindings?: string[];
};

/** `ConnectionEgressFlow`: a connection, what its runs would open, and the jobs that cite or bind it. */
export type ConnectionEgressFlow = {
  connection_id?: string;
  connection_name?: string;
  connection_type?: string;
  project_id?: string;
  managed?: boolean;
  destinations?: EgressDestination[];
  jobs?: EgressJobUse[];
  /** The refusal that launching a run citing it would return (400 `RUN_CONNECTION_INVALID`). */
  refused?: string;
};

/**
 * `GET /connections/egress-flows`: the connections of ALL the projects the caller reads (`/project/read`),
 * read-only. These are not firewall rules: they are the destinations that the NetworkPolicy of a run
 * opens when its job cites or binds the connection (ADR 0019, 0109).
 */
export const listEgressFlows = (signal?: AbortSignal) =>
  apiFetch<ConnectionEgressFlow[]>({ url: '/connections/egress-flows', method: 'GET', signal });

export const firewallKeys = {
  rules: (tenant: string) => [tenant, 'firewall-rules'] as const,
  rule: (tenant: string, id: string) => [tenant, 'firewall-rule', id] as const,
  egress: (tenant: string) => [tenant, 'connection-egress-flows'] as const,
};

export const egressFlowsQuery = (tenant: string) =>
  queryOptions({ queryKey: firewallKeys.egress(tenant), queryFn: ({ signal }) => listEgressFlows(signal) });

export const firewallRulesQuery = (tenant: string) =>
  queryOptions({ queryKey: firewallKeys.rules(tenant), queryFn: ({ signal }) => listFirewallRules(signal) });

export const firewallRuleQuery = (tenant: string, id: string) =>
  queryOptions({
    queryKey: firewallKeys.rule(tenant, id),
    queryFn: ({ signal }) => getFirewallRule(id, signal),
  });
