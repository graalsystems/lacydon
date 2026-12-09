// SPDX-License-Identifier: Apache-2.0
import { mcpSnippets } from '@/components/shell/connect-agent';

/**
 * Ce qu'on donne à l'utilisateur après la création d'un jeton : obtenir un jeton d'accès, puis
 * brancher Claude Code sur le serveur MCP. Pur, testé par `token-snippets.test.ts`.
 *
 * Le secret client n'apparaît JAMAIS dans une commande : `read -rs` le lit sans écho (il n'entre ni
 * dans l'historique du shell, ni dans le presse-papiers avec la commande), puis il passe à `curl`
 * par l'entrée standard (`client_secret@-`) — pas dans la liste des processus. C'est la forme de
 * `client_credentials_token` (`dev/lib/common.sh`). Le serveur MCP relaie le jeton présenté tel quel
 * (mode « jeton présenté », `web/apps/mcp/CLAUDE.md`) : c'est bien un JETON D'ACCÈS qu'il attend,
 * pas le secret.
 */
export const SECRET_VAR = 'GRAAL_AGENT_CLIENT_SECRET';
export const TOKEN_VAR = 'GRAAL_AGENT_TOKEN';

/** `<keycloak>/realms/<realm>/protocol/openid-connect/token` — le realm du tenant. */
export function tokenEndpoint(oidcBaseUrl: string, realm: string): string {
  return `${oidcBaseUrl.replace(/\/+$/u, '')}/realms/${encodeURIComponent(realm)}/protocol/openid-connect/token`;
}

/** Deux commandes : lire le secret sans écho, puis échanger `client_credentials` contre un jeton. */
export function accessTokenCommand(tokenUrl: string, clientId: string): string {
  return [
    `read -rs ${SECRET_VAR}`,
    `export ${TOKEN_VAR}=$(printf '%s' "$${SECRET_VAR}" | curl -s \\`,
    '  --data-urlencode grant_type=client_credentials \\',
    `  --data-urlencode client_id=${clientId} \\`,
    '  --data-urlencode "client_secret@-" \\',
    `  ${tokenUrl} | jq -r .access_token)`,
  ].join('\n');
}

/** L'extrait `claude mcp add` : le même que le panneau « Connecter un agent » de la barre supérieure. */
export const claudeMcpAddCommand = (mcpUrl: string): string => mcpSnippets(mcpUrl).claudeCode;
