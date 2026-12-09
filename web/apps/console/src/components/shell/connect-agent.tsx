// SPDX-License-Identifier: Apache-2.0
import { CheckIcon, CopyIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { Button } from '@/components/ui/button';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';

const TOKEN_VAR = '$' + '{GRAAL_AGENT_TOKEN}';

/**
 * Snippets de connexion MCP. Jamais de jeton en clair : la variable d'environnement est référencée.
 *
 * Les GUILLEMETS SIMPLES de `--header` sont la moitié du travail. Entre guillemets doubles, le shell
 * remplace `${GRAAL_AGENT_TOKEN}` au moment du `claude mcp add` : c'est alors le jeton d'accès — qui
 * expire — qui est écrit en clair dans la configuration de Claude Code, et le renouveler ne change
 * plus rien. Entre guillemets simples, la configuration garde la RÉFÉRENCE, que Claude Code développe
 * avec son propre environnement à chaque démarrage. Mesuré le 2026-09-28 avec Claude Code 2.1.281
 * (portées `local` et `user`, serveur local qui journalise l'en-tête reçu, un processus `claude` par
 * mesure) : guillemets simples → `Bearer <valeur courante de la variable>`, variable absente →
 * avertissement « Missing environment variables » ; guillemets doubles → toujours le jeton du jour
 * de l'ajout.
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
 * L'adresse à coller dans claude.ai (Paramètres › Connecteurs › Ajouter un connecteur personnalisé).
 * Elle porte le tenant (`/t/<tenant>/mcp`) : c'est ce chemin qui annonce l'authentification OAuth
 * (`WWW-Authenticate` + métadonnées), alors que `/mcp` reste réservé au jeton d'agent de Claude Code.
 * Vide quand l'adresse du serveur MCP ou le tenant manquent, ou ne se termine pas par `/mcp`.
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
 * Bloc de code copiable. Exporté pour l'écran de création d'un jeton (lot L4), qui donne les mêmes
 * extraits avec l'identifiant du client créé.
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
