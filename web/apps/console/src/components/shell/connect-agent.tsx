// SPDX-License-Identifier: Apache-2.0
import { CheckIcon, CopyIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { Button } from '@/components/ui/button';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';

const TOKEN_VAR = '$' + '{GRAAL_AGENT_TOKEN}';

/**
 * MCP connection snippets. Never a token in clear text: the environment variable is referenced.
 *
 * The SINGLE QUOTES of `--header` are half the work. Between double quotes, the shell
 * replaces `${GRAAL_AGENT_TOKEN}` at the time of `claude mcp add`: it is then the access token — which
 * expires — that is written in clear text in the Claude Code configuration, and renewing it no longer
 * changes anything. Between single quotes, the configuration keeps the REFERENCE, which Claude Code expands
 * with its own environment at each startup. Measured on 2026-09-28 with Claude Code 2.1.281
 * (`local` and `user` scopes, local server that logs the received header, one `claude` process per
 * measurement): single quotes → `Bearer <current value of the variable>`, variable absent →
 * "Missing environment variables" warning; double quotes → always the token of the day
 * it was added.
 */
export function mcpSnippets(mcpUrl: string) {
  return {
    claudeCode: `claude mcp add --transport http graal ${mcpUrl} \\\n  --header 'Authorization: Bearer ${TOKEN_VAR}'`,
    anyClient: JSON.stringify(
      {
        mcpServers: {
          graal: { type: 'http', url: mcpUrl, headers: { Authorization: `Bearer ${TOKEN_VAR}` } },
        },
      },
      null,
      2,
    ),
  };
}

/**
 * The address to paste into claude.ai (Settings › Connectors › Add custom connector).
 * It carries the tenant (`/t/<tenant>/mcp`): it is this path that announces OAuth authentication
 * (`WWW-Authenticate` + metadata), while `/mcp` remains reserved for the Claude Code agent token.
 * Empty when the MCP server address or the tenant is missing, or the address does not end with `/mcp`.
 */
export function mcpConnectorUrl(mcpUrl: string, tenantId: string | undefined): string {
  if (!mcpUrl || !tenantId || !mcpUrl.endsWith('/mcp')) return '';
  return `${mcpUrl.slice(0, -'/mcp'.length)}/t/${encodeURIComponent(tenantId)}/mcp`;
}

function Highlighted({ code }: { code: string }) {
  const parts = code.split(TOKEN_VAR);
  return (
    <>
      {parts.map((part, index) => (
        <span key={index}>
          {part}
          {index < parts.length - 1 && <span className="text-agent-text">{TOKEN_VAR}</span>}
        </span>
      ))}
    </>
  );
}

/**
 * Copyable code block. Exported for the token creation screen (lot L4), which gives the same
 * snippets with the id of the created client.
 */
export function Snippet({ code, testId }: { code: string; testId?: string }) {
  const { t } = useTranslation();
  const [copied, setCopied] = useState(false);
  const copy = async () => {
    try {
      await navigator.clipboard.writeText(code);
      setCopied(true);
      toast.success(t('agents.connect.copied'));
      window.setTimeout(() => setCopied(false), 1500);
    } catch {
      toast.error(t('agents.connect.copy'));
    }
  };
  return (
    <div
      className="group relative rounded-lg border bg-background"
      {...(testId ? { 'data-testid': testId } : {})}
    >
      <pre className="overflow-x-auto p-3 pr-10 font-mono text-2xs leading-5 text-foreground">
        <code>
          <Highlighted code={code} />
        </code>
      </pre>
      <Button
        variant="ghost"
        size="icon-xs"
        onClick={() => void copy()}
        className="absolute top-2 right-2"
        aria-label={t('agents.connect.copy')}
      >
        {copied ? <CheckIcon className="text-success" /> : <CopyIcon />}
      </Button>
    </div>
  );
}

export function ConnectAgent({ mcpUrl, tenantId }: { mcpUrl: string; tenantId?: string }) {
  const { t } = useTranslation();
  const snippets = mcpSnippets(mcpUrl);
  const connectorUrl = mcpConnectorUrl(mcpUrl, tenantId);
  return (
    <Tabs defaultValue="claude-code" className="gap-2.5">
      <TabsList className="h-8 w-full">
        <TabsTrigger value="claude-code" className="text-xs">
          {t('agents.connect.claudeCode')}
        </TabsTrigger>
        <TabsTrigger value="any-client" className="text-xs">
          {t('agents.connect.anyClient')}
        </TabsTrigger>
        {connectorUrl && (
          <TabsTrigger value="claude-ai" className="text-xs">
            {t('agents.connect.claudeAi')}
          </TabsTrigger>
        )}
      </TabsList>
      <TabsContent value="claude-code">
        <Snippet code={snippets.claudeCode} />
      </TabsContent>
      <TabsContent value="any-client">
        <Snippet code={snippets.anyClient} />
      </TabsContent>
      {connectorUrl && (
        <TabsContent value="claude-ai" className="space-y-2">
          <Snippet code={connectorUrl} testId="connect-claude-ai-url" />
          <p className="text-xs leading-5 text-muted-foreground">{t('agents.connect.claudeAiHint')}</p>
        </TabsContent>
      )}
      <p className="text-xs leading-5 text-muted-foreground">{t('agents.connect.hint')}</p>
    </Tabs>
  );
}
