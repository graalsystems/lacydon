// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import {
  accessTokenCommand,
  claudeMcpAddCommand,
  SECRET_VAR,
  TOKEN_VAR,
  tokenEndpoint,
} from './token-snippets';

describe('extraits pour brancher un agent', () => {
  it('le point de jeton est celui du realm du tenant', () => {
    expect(tokenEndpoint('https://auth.dev.graal.systems/', 'energie-demo')).toBe(
      'https://auth.dev.graal.systems/realms/energie-demo/protocol/openid-connect/token',
    );
  });

  it('le secret est lu sans écho puis passé par l’entrée standard : jamais écrit dans la commande', () => {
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
    // Ni `-u id:secret` (liste des processus), ni valeur en argument.
    expect(command).not.toMatch(/ -u /u);
  });

  it('`claude mcp add` présente le JETON d’accès (mode « jeton présenté » du serveur MCP)', () => {
    const command = claudeMcpAddCommand('https://mcp.dev.graal.systems/mcp');
    expect(command).toContain('claude mcp add --transport http graal https://mcp.dev.graal.systems/mcp');
    expect(command).toContain(`Authorization: Bearer $${'{'}${TOKEN_VAR}}`);
    expect(command).not.toContain(SECRET_VAR);
  });

  it('l’en-tête est entre guillemets SIMPLES : la configuration garde la variable, pas le jeton qui expire', () => {
    const command = claudeMcpAddCommand('https://mcp.dev.graal.systems/mcp');
    // Entre guillemets doubles, le shell écrirait le jeton du jour dans la configuration de Claude
    // Code ; le renouveler (étape 1) ne changerait plus l'en-tête envoyé.
    expect(command).toContain(`--header 'Authorization: Bearer $${'{'}${TOKEN_VAR}}'`);
    expect(command).not.toContain('"Authorization');
  });
});
