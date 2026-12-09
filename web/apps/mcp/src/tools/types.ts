// SPDX-License-Identifier: Apache-2.0
import type { z } from 'zod';
import type { GraalApiClient } from '../api/client.ts';
import type { TenantConfig } from '../config.ts';
import { OutOfScopeError } from '../api/errors.ts';

/**
 * Opération du contrat derrière un outil. Vérifiée contre `merged.yaml` par `test/contract.test.ts`.
 * `DELETE` n'est admis que sur un outil marqué `destructive` (même test) — ADR 0022. `PUT` ne sert
 * qu'à l'apply par nom (`update_workflow`, ADR 0102) : une édition reste un JSON Patch.
 */
export type ContractOperation = {
  method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';
  /** Chemin tel qu'écrit dans le contrat, avec ses accolades. */
  path: string;
  operationId: string;
  /** Quand l'outil n'appelle cette opération que dans un cas précis. */
  when?: string;
};

export type NotifyInput = {
  icon: string;
  subject: string;
  body: string;
  vars: Record<string, string>;
  /**
   * Identifiants internes des utilisateurs destinataires (voir `recipientsFor`). Le backend range
   * chaque notification sous `to` et ne la rend qu'à cet utilisateur : une liste vide, c'est un
   * badge qui ne s'allumera pour personne.
   */
  to: string[];
};

export type NotifyResult = { delivered: boolean; recipients: string[]; reason?: string };

export type ToolContext = {
  api: GraalApiClient;
  tenant: TenantConfig;
  /** Pousse une notification « Agent » dans la console. Ne fait jamais échouer l'action. */
  notify: (input: NotifyInput) => Promise<NotifyResult>;
};

export type ToolDefinition<Shape extends z.ZodRawShape = z.ZodRawShape> = {
  name: string;
  title: string;
  description: string;
  inputShape: Shape;
  /** `false` pour les outils d'écriture (ils notifient, et passent par la garde de projet). */
  readOnly: boolean;
  /**
   * Écriture qui arrête ou supprime (ADR 0022). Annoncée `destructiveHint: true` au protocole, et
   * **enregistrée seulement si `GRAAL_MCP_ALLOW_DESTRUCTIVE=1`** : par défaut, un agent ne détruit rien.
   */
  destructive?: boolean;
  /**
   * L'outil peut rendre une valeur enveloppée dans `RevealedSecret` (`src/api/redact.ts`) : le filet
   * la laisse passer pour lui seul. **Un seul outil le déclare : `create_trigger`** (secret HMAC d'un
   * webhook, rendu par le backend à la création seulement) — `test/contract.test.ts` y veille.
   */
  revealsSecret?: boolean;
  /** Rejouer l'appel avec les mêmes arguments n'a pas d'effet de plus (annotation `idempotentHint`). */
  idempotent?: boolean;
  operations: ContractOperation[];
  run: (context: ToolContext, args: z.infer<z.ZodObject<Shape>>) => Promise<unknown>;
};

/** Sucre de typage : garde l'inférence de `args` tout en gardant le type large pour le registre. */
export function defineTool<Shape extends z.ZodRawShape>(definition: ToolDefinition<Shape>): ToolDefinition {
  return definition as unknown as ToolDefinition;
}

/**
 * Garde-fou de projet : quand l'Application graal est limitée à un projet (démo : `previsions`),
 * tout outil qui nomme un autre projet est refusé **avant** l'appel réseau.
 * Ce n'est pas la frontière de sécurité — c'est le RBAC du backend qui l'est — mais c'est ce qui
 * rend le refus lisible pour l'agent, et immédiat à l'écran.
 */
export function assertProjectAllowed(tenant: TenantConfig, projectId: string): void {
  if (tenant.projectId && tenant.projectId !== projectId) {
    throw new OutOfScopeError(
      `L'agent du tenant « ${tenant.tenant} » est limité au projet « ${tenant.projectId} » : le projet « ${projectId} » lui est fermé.`,
      'Utiliser list_projects pour voir ce qui est accessible.',
    );
  }
}
