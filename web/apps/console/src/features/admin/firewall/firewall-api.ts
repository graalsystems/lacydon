// SPDX-License-Identifier: Apache-2.0
import { apiFetch, type JsonPatchOperation } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * Pare-feu (lot L5) — tags `firewall` / `firewall rules` : règles d'accès du tenant et vérification
 * d'une adresse. TODO client généré : appels typés locaux tant que C7 n'a pas régénéré `@graal/api`.
 *
 * Ce que le backend fait vraiment (lecture de `firewall/`, revue du 27/09) :
 *   - lecture et écriture exigent `/tenant/admin` côté backend, et la règle est validée (sens, protocole,
 *     ports, CIDR IPv4) depuis le 2026-10-06 (`FirewallRuleValidation`) ;
 *   - rien n'APPLIQUE les règles ENTRANTES au trafic (porting README #20) ; les sortantes alimentent
 *     les NetworkPolicy des runs ;
 *   - `checkAccessByIp` normalise le sens depuis le 2026-10-06 (`fix/firewall-checkip`) : une règle
 *     entrante dont la source contient l'adresse l'autorise ; un nom d'hôte rend 400.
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

/** Média `application/vnd.graal.systems.v1.firewall.rule+json`, exigé par le routeur. */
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

// --- flux sortants ouverts par les connexions (2026-11-06) --------------------------------------

/** `ConnectionEgressDestination` : `host` (hôte:port hors cluster), `cluster` (namespace:port), `fqdn` (nom exact, 443), `pinned`. */
export type EgressDestination = {
  kind?: 'host' | 'cluster' | 'fqdn' | 'pinned' | string;
  host?: string;
  namespace?: string;
  port?: number;
  /** `pinned` : l'adresse épinglée derrière le nom. */
  address?: string;
};

export type EgressJobUse = {
  job_id?: string;
  job_name?: string;
  /** Cité dans `options.connections`. */
  cited?: boolean;
  /** Rôles des liaisons (`options.connection_bindings`, ADR 0109) : `source`, `destination`. */
  bindings?: string[];
};

/** `ConnectionEgressFlow` : une connexion, ce que ses runs ouvriraient, et les jobs qui la citent ou la lient. */
export type ConnectionEgressFlow = {
  connection_id?: string;
  connection_name?: string;
  connection_type?: string;
  project_id?: string;
  managed?: boolean;
  destinations?: EgressDestination[];
  jobs?: EgressJobUse[];
  /** Le refus que rendrait le lancement d'un run qui la cite (400 `RUN_CONNECTION_INVALID`). */
  refused?: string;
};

/**
 * `GET /connections/egress-flows` : les connexions de TOUS les projets que l'appelant lit (`/project/read`), en
 * lecture seule. Ce ne sont pas des règles du pare-feu : ce sont les destinations que la NetworkPolicy d'un run
 * ouvre quand son job cite ou lie la connexion (ADR 0019, 0109).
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
