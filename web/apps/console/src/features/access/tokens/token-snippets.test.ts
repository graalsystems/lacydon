// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import {
  accessTokenCommand,
  claudeMcpAddCommand,
  SECRET_VAR,
  TOKEN_VAR,
  tokenEndpoint,
} from './token-snippets';

describe('snippets to plug in an agent', () => {
  it('the token endpoint is that of the tenant realm', () => {
    expect(tokenEndpoint('https://auth.dev.graal.systems/', 'energie-demo')).toBe(
      'https://auth.dev.graal.systems/realms/energie-demo/protocol/openid-connect/token',
    );
  });

  it('the secret is read without echo then passed through standard input: never written in the command', () => {
    const command = accessTokenCommand(
      'https://auth.dev.graal.systems/realms/energie-demo/protocol/openid-connect/token',
      'idn_42',
    );
    expect(command.split('\n')).toEqual([
      `read -rs ${SECRET_VAR}`,
      `export ${TOKEN_VAR}=$(printf '%s' "$${SECRET_VAR}" | curl -s \\`,
      '  --data-urlencode grant_type=client_credentials \\',
      '  --data-urlencode client_id=idn_42 \\',
      '  --data-urlencode "client_secret@-" \\',
      '  https://auth.dev.graal.systems/realms/energie-demo/protocol/openid-connect/token | jq -r .access_token)',
    ]);
    // Neither `-u id:secret` (process list), nor a value as an argument.
    expect(command).not.toMatch(/ -u /u);
  });

  it('`claude mcp add` presents the access TOKEN (the MCP server’s “presented token” mode)', () => {
    const command = claudeMcpAddCommand('https://mcp.dev.graal.systems/mcp');
    expect(command).toContain('claude mcp add --transport http graal https://mcp.dev.graal.systems/mcp');
    expect(command).toContain(`Authorization: Bearer $${'{'}${TOKEN_VAR}}`);
    expect(command).not.toContain(SECRET_VAR);
  });

  it('the header is between SINGLE quotes: the configuration keeps the variable, not the expiring token', () => {
    const command = claudeMcpAddCommand('https://mcp.dev.graal.systems/mcp');
    // Between double quotes, the shell would write today's token in the Claude
    // Code configuration; renewing it (step 1) would no longer change the header sent.
    expect(command).toContain(`--header 'Authorization: Bearer $${'{'}${TOKEN_VAR}}'`);
    expect(command).not.toContain('"Authorization');
  });
});
