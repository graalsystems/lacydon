// SPDX-License-Identifier: Apache-2.0
import { McpServer } from '@modelcontextprotocol/sdk/server/mcp.js';
import type { CallToolResult } from '@modelcontextprotocol/sdk/types.js';
import { GraalApiClient } from './api/client.ts';
import type { TokenSource } from './auth/token.ts';
import { resolveTenant, type ServerConfig, type TenantConfig } from './config.ts';
import { createNotifier } from './notify.ts';
import { instrumentToolCall, type TraceContext } from './telemetry.ts';
import { exposedTools, type McpProfile } from './tools/index.ts';
import { invokeTool } from './tools/governance.ts';
import { registerCatalogResources } from './resources.ts';
import type { ToolContext, ToolDefinition } from './tools/index.ts';

/**
 * Fabrique un serveur MCP **lié à un seul tenant**.
 *
 * Le tenant est résolu une fois, à l'ouverture de la session (variable d'environnement en stdio,
 * en-tête `X-Graal-Tenant` en HTTP) et n'est jamais un argument d'outil : un agent ne peut donc pas
 * changer de tenant en cours de route.
 */

export const SERVER_NAME = 'graal';
export const SERVER_VERSION = '0.1.0';

/** Instructions du serveur : elles disent au modèle ce qui est exposé à CETTE session. */
export function instructions(tools: ToolDefinition[], allowDestructive: boolean): string {
  const read = tools.filter((t) => t.readOnly).length;
  const destructive = tools.filter((t) => t.destructive).length;
  const write = tools.length - read;
  return [
    'Serveur MCP de la plateforme data & IA graal.',
    '',
    `${tools.length} outils : ${read} en lecture, ${write} en écriture${destructive ? ` (dont ${destructive} destructifs)` : ''}.`,
    allowDestructive
      ? "Les outils destructifs (arrêt d'un run ou d'un backfill, suppression d'un espace de travail, de fichiers ou d'un déclencheur) sont ouverts par l'exploitant : les appeler seulement sur demande explicite de l'utilisateur."
      : "Aucun outil destructif n'est exposé sur ce serveur : un agent n'arrête ni ne supprime rien (GRAAL_MCP_ALLOW_DESTRUCTIVE n'est pas posé).",
    '',
    "Le tenant est porté par les identifiants du serveur, jamais par un argument : aucun outil n'en prend.",
    'Chaque action d’écriture pousse une notification visible en direct dans la console, avec l’acteur agent-mcp.',
    'Aucun outil ne renvoie la valeur d’un secret, un jeton ou une clé : list_secrets ne donne que des noms.',
    'Seule exception : create_trigger rend UNE fois le secret de signature du webhook qu’il vient de créer ; le transmettre à l’utilisateur, ne pas le recopier ailleurs.',
    'Une connexion de données (create_connection) désigne son secret par secret_id : aucun outil n’en accepte ni n’en rend la valeur.',
    '',
    'Données : search_catalog (facettes) → get_table (colonnes, qualified_name) → preview_table → query_sql avec ce',
    'qualified_name. Ne jamais deviner le nom SQL d’une table : une table sans qualified_name ne se requête pas.',
    '',
    'Workflows : validate_workflow → create_workflow (ou update_workflow, par nom) → run_workflow →',
    'get_workflow_run_steps (sorties, progression). Une étape approval ne se décide (decide_workflow_step) que',
    'sur instruction explicite de l’utilisateur.',
    '',
    'Erreurs : un outil qui répond `kind: "feature_disabled"` (HTTP 501) signale une fonction coupée sur cette',
    "installation. C'est une réponse légitime du contrat, pas une panne : ne pas réessayer, changer de voie.",
    '',
    "Gouvernance : graal-api applique la politique de l'agent. Une action soumise à validation rend",
    '`status: "pending_approval"` avec un `approval_id` : rien n’a été exécuté. Suivre get_approval_status, puis',
    'rappeler le même outil avec les mêmes arguments et `approval_id` une fois la demande « approved ».',
    'Les refus (`agent_revoked`, `agent_not_allowed`, `agent_outside_hours`, `agent_rate_limited`, `agent_compute_not_allowed`, `agent_cost_limit`, `agent_capacity_limit`) ne se contournent pas.',
  ].join('\n');
}

export type SessionOptions = {
  /** `read` : seuls les outils de lecture sont enregistrés (`?profile=read`, voir `tools/index.ts`). */
  profile?: McpProfile;
  config: ServerConfig;
  tenant: TenantConfig;
  tokens: TokenSource;
  /** Le `traceparent` entrant de la requête HTTP (déjà validé), repris par chaque appel d'outil. */
  inboundTrace?: TraceContext | undefined;
};

export function createToolContext(options: SessionOptions): ToolContext {
  const api = new GraalApiClient(options.config, options.tenant, options.tokens);
  return { api, tenant: options.tenant, notify: createNotifier(api, options.config.notify) };
}

function asResult(payload: unknown, isError: boolean): CallToolResult {
  // Le filet de sécurité (aucune valeur rangée sous un nom de secret ne sort, succès comme erreur) est
  // déjà passé par `invokeTool` ; le repasser ici masquerait le `RevealedSecret` qu'un outil
  // `revealsSecret` (create_trigger, secret d'un webhook rendu une fois) a eu le droit de rendre.
  return {
    content: [{ type: 'text', text: JSON.stringify(payload, null, 2) }],
    ...(isError ? { isError: true } : {}),
  };
}

/**
 * Chaque appel d'outil passe par `instrumentToolCall` (`src/telemetry.ts`) : une ligne JSON sur
 * stderr (nom, lecture seule, durée, issue, tenant, traceId — JAMAIS les arguments ni le résultat),
 * les deux métriques Prometheus, et un `traceparent` W3C posé sur toutes les requêtes de l'outil.
 */
function register(
  server: McpServer,
  tool: ToolDefinition,
  context: ToolContext,
  traceSampleRatio: number,
  inboundTrace?: TraceContext,
): void {
  server.registerTool(
    tool.name,
    {
      title: tool.title,
      description: tool.description,
      inputSchema: tool.inputShape,
      annotations: {
        title: tool.title,
        readOnlyHint: tool.readOnly,
        // Seuls les outils marqués `destructive` le sont, et ils ne sont enregistrés que sur option.
        destructiveHint: tool.destructive === true,
        idempotentHint: tool.readOnly || tool.idempotent === true,
        openWorldHint: true,
      },
    },
    async (args: unknown): Promise<CallToolResult> => {
      const { payload, isError } = await instrumentToolCall(
        {
          tool: tool.name,
          readOnly: tool.readOnly,
          tenant: context.tenant.tenant,
          sampleRatio: traceSampleRatio,
          inbound: inboundTrace,
        },
        () => invokeTool(tool, context, args, { allowReveal: tool.revealsSecret === true }),
      );
      return asResult(payload, isError);
    },
  );
}

/** Serveur MCP prêt à être branché sur un transport. */
export function createServer(options: SessionOptions): McpServer {
  const allowDestructive = options.config.allowDestructive;
  const tools = exposedTools(allowDestructive, options.profile);
  const server = new McpServer(
    { name: SERVER_NAME, version: SERVER_VERSION },
    { capabilities: { tools: {} }, instructions: instructions(tools, allowDestructive) },
  );
  const context = createToolContext(options);
  for (const tool of tools)
    register(server, tool, context, options.config.traceSampleRatio, options.inboundTrace);
  // Le catalogue et le glossaire en ressources, pour une base de connaissances (ADR 0123) : des
  // lectures, servies à tout profil, sous l'identité de la session comme les outils.
  registerCatalogResources(server, context);
  return server;
}

/** Ouvre une session pour un tenant donné : lève `UnknownTenantError` si le tenant est inconnu. */
export function openSession(
  config: ServerConfig,
  tokens: TokenSource,
  requestedTenant?: string,
  profile?: McpProfile,
  inboundTrace?: TraceContext,
): McpServer {
  const tenant = resolveTenant(config, requestedTenant);
  return createServer({
    config,
    tenant,
    tokens,
    ...(profile ? { profile } : {}),
    ...(inboundTrace ? { inboundTrace } : {}),
  });
}
