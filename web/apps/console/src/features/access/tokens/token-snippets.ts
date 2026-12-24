// SPDX-License-Identifier: Apache-2.0
import { mcpSnippets } from '@/components/shell/connect-agent';

/**
 * What the user is given after creating a token: get an access token, then
 * plug Claude Code into the MCP server. Pure, tested by `token-snippets.test.ts`.
 *
 * The client secret NEVER appears in a command: `read -rs` reads it without echo (it enters neither
 * the shell history nor the clipboard with the command), then it goes to `curl`
 * through standard input (`client_secret@-`) — not in the process list. This is the form of
 * `client_credentials_token` (`dev/lib/common.sh`). The MCP server relays the presented token as is
 * ("presented token" mode, `web/apps/mcp/CLAUDE.md`): it is indeed an ACCESS TOKEN it expects,
 * not the secret.
 */
export const SECRET_VAR = 'GRAAL_AGENT_CLIENT_SECRET';
export const TOKEN_VAR = 'GRAAL_AGENT_TOKEN';

/** `<keycloak>/realms/<realm>/protocol/openid-connect/token` — the tenant realm. */
export function tokenEndpoint(oidcBaseUrl: string, realm: string): string {
  return `${oidcBaseUrl.replace(/\/+$/u, '')}/realms/${encodeURIComponent(realm)}/protocol/openid-connect/token`;
}

/** Two commands: read the secret without echo, then exchange `client_credentials` for a token. */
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

/** The `claude mcp add` snippet: the same as the "Connect an agent" panel of the top bar. */
export const claudeMcpAddCommand = (mcpUrl: string): string => mcpSnippets(mcpUrl).claudeCode;
