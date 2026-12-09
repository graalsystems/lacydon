// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { mcpConnectorUrl, mcpSnippets } from './connect-agent';

describe('mcpConnectorUrl', () => {
  it('compose l’adresse du connecteur claude.ai avec le tenant', () => {
    expect(mcpConnectorUrl('https://mcp.dev.graal.systems/mcp', 'energie-demo')).toBe(
      'https://mcp.dev.graal.systems/t/energie-demo/mcp',
    );
  });

  it('reste vide sans tenant, sans adresse ou hors forme /mcp', () => {
    expect(mcpConnectorUrl('https://mcp.dev.graal.systems/mcp', undefined)).toBe('');
    expect(mcpConnectorUrl('', 'energie-demo')).toBe('');
    expect(mcpConnectorUrl('https://mcp.dev.graal.systems/autre', 'energie-demo')).toBe('');
  });
});

describe('mcpSnippets (Claude Code)', () => {
  it('garde le jeton d’agent par référence, inchangé', () => {
    expect(mcpSnippets('https://mcp.dev.graal.systems/mcp').claudeCode).toBe(
      "claude mcp add --transport http graal https://mcp.dev.graal.systems/mcp \\\n  --header 'Authorization: Bearer ${GRAAL_AGENT_TOKEN}'",
    );
  });
});
