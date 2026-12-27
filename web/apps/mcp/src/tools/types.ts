// SPDX-License-Identifier: Apache-2.0
import type { z } from 'zod';
import type { GraalApiClient } from '../api/client.ts';
import type { TenantConfig } from '../config.ts';
import { OutOfScopeError } from '../api/errors.ts';

/**
 * Contract operation behind a tool. Checked against `merged.yaml` by `test/contract.test.ts`.
 * `DELETE` is only allowed on a tool marked `destructive` (same test) — ADR 0022. `PUT` only serves
 * apply by name (`update_workflow`, ADR 0102): an edit remains a JSON Patch.
 */
export type ContractOperation = {
  method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';
  /** Path as written in the contract, with its braces. */
  path: string;
  operationId: string;
  /** When the tool only calls this operation in a specific case. */
  when?: string;
};

/**
 * Whom to tell (internal identifiers of users, see `recipientsFor`), and the project it is about: `graal-api` lets a
 * writer of a project tell the people who read it, and nobody else; without a project, only an administrator notifies.
 */
export type Recipients = { users: string[]; projectId?: string };

export type NotifyInput = {
  icon: string;
  subject: string;
  body: string;
  vars: Record<string, string>;
  /**
   * The backend files each notification under its recipient and returns it only to that user: an empty list is a
   * badge that will light up for nobody.
   */
  to: Recipients;
};

export type NotifyResult = { delivered: boolean; recipients: string[]; reason?: string };

export type ToolContext = {
  api: GraalApiClient;
  tenant: TenantConfig;
  /** Pushes an "Agent" notification to the console. Never makes the action fail. */
  notify: (input: NotifyInput) => Promise<NotifyResult>;
};

export type ToolDefinition<Shape extends z.ZodRawShape = z.ZodRawShape> = {
  name: string;
  title: string;
  description: string;
  inputShape: Shape;
  /** `false` for write tools (they notify, and go through the project guard). */
  readOnly: boolean;
  /**
   * Write that stops or deletes (ADR 0022). Announced `destructiveHint: true` in the protocol, and
   * **registered only if `GRAAL_MCP_ALLOW_DESTRUCTIVE=1`**: by default, an agent destroys nothing.
   */
  destructive?: boolean;
  /**
   * The tool may return a value wrapped in `RevealedSecret` (`src/api/redact.ts`): the net
   * lets it through for this tool alone. **A single tool declares it: `create_trigger`** (HMAC secret of a
   * webhook, returned by the backend at creation only) — `test/contract.test.ts` sees to it.
   */
  revealsSecret?: boolean;
  /** Replaying the call with the same arguments has no additional effect (`idempotentHint` annotation). */
  idempotent?: boolean;
  operations: ContractOperation[];
  run: (context: ToolContext, args: z.infer<z.ZodObject<Shape>>) => Promise<unknown>;
};

/** Typing sugar: keeps the inference of `args` while keeping the wide type for the registry. */
export function defineTool<Shape extends z.ZodRawShape>(definition: ToolDefinition<Shape>): ToolDefinition {
  return definition as unknown as ToolDefinition;
}

/**
 * Project guardrail: when the graal Application is limited to a project (demo: `previsions`),
 * any tool that names another project is refused **before** the network call.
 * It is not the security boundary — the backend's RBAC is — but it is what
 * makes the refusal readable for the agent, and immediate on screen.
 */
export function assertProjectAllowed(tenant: TenantConfig, projectId: string): void {
  if (tenant.projectId && tenant.projectId !== projectId) {
    throw new OutOfScopeError(
      `The agent of tenant "${tenant.tenant}" is limited to project "${tenant.projectId}": project "${projectId}" is closed to it.`,
      'Use list_projects to see what is accessible.',
    );
  }
}
