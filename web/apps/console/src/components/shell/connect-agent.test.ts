// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { mcpConnectorUrl, mcpSnippets } from './connect-agent';

describe('mcpConnectorUrl', () => {
  it('composes the claude.ai connector address with the tenant', () => {
    expect(mcpConnectorUrl('https://mcp.dev.graal.systems/mcp', 'energie-demo')).toBe(
      'https://mcp.dev.graal.systems/t/energie-demo/mcp',
    );
  });

  it('stays empty without a tenant, without an address or outside the /mcp form', () => {
    expect(mcpConnectorUrl('https://mcp.dev.graal.systems/mcp', undefined)).toBe('');
    expect(mcpConnectorUrl('', 'energie-demo')).toBe('');
    expect(mcpConnectorUrl('https://mcp.dev.graal.systems/other', 'energie-demo')).toBe('');
  });
});

describe('mcpSnippets (Claude Code)', () => {
  it('keeps the agent token by reference, unchanged', () => {
    expect(mcpSnippets('https://mcp.dev.graal.systems/mcp').claudeCode).toBe(
      "claude mcp add --transport http graal https://mcp.dev.graal.systems/mcp \\\n  --header 'Authorization: Bearer ${GRAAL_AGENT_TOKEN}'",
    );
  });
});
