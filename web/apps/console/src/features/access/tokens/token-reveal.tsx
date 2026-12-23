// SPDX-License-Identifier: Apache-2.0
import { useNavigate } from '@tanstack/react-router';
import { CheckIcon, CircleCheckIcon, CopyIcon, TriangleAlertIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { useSession } from '@/auth/auth-store';
import { Snippet } from '@/components/shell/connect-agent';
import { Button } from '@/components/ui/button';
import { runtimeEnv } from '@/lib/env';
import { accessHref, type TokenKind } from '../access-api';
import { CopyValue } from '../copy-value';
import { accessTokenCommand, claudeMcpAddCommand, tokenEndpoint } from './token-snippets';

/** What the wizard keeps, IN MEMORY only, for the time of one display. */
export type RevealedToken = {
  kind: TokenKind;
  name: string;
  clientId: string;
  secret: string | undefined;
  /** The assignment that bounds an agent token: granted, refused (with the reason), or not applicable. */
  grant:
    { status: 'granted'; role: string; project: string } | { status: 'failed'; detail: string } | undefined;
};

/**
 * ONE-TIME display of a token secret. It is neither in the URL, nor in the cache, nor in the
 * browser storage: leaving this screen loses it. The two snippets to plug in an
 * agent follow — neither contains the secret (`token-snippets.ts`).
 */
export function TokenReveal({ tenantId, token }: { tenantId: string; token: RevealedToken }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const session = useSession();
  const env = runtimeEnv();
  const realm = session?.realm ?? tenantId;

  return (
    <div className="space-y-6" data-testid="token-reveal">
      <div className="flex items-start gap-3 rounded-xl border bg-surface-1 px-4 py-3">
        <CircleCheckIcon className="mt-0.5 size-4 shrink-0 text-success" aria-hidden />
        <div className="space-y-1">
          <p className="text-sm font-medium text-foreground">
            {t('access.tokens.reveal.title', { name: token.name })}
          </p>
          <p className="text-control text-muted-foreground">
            {token.kind === 'agent' ? t('access.tokens.kindHelp.agent') : t('access.tokens.kindHelp.api')}
          </p>
        </div>
      </div>

      <dl className="grid gap-3 text-control">
        <div className="space-y-1">
          <dt className="text-muted-foreground">{t('access.tokens.reveal.clientId')}</dt>
          <dd>
            <CopyValue
              value={token.clientId}
              label={t('access.tokens.reveal.clientId')}
              testId="token-client-id"
            />
          </dd>
        </div>
        <div className="space-y-1">
          <dt className="text-muted-foreground">{t('access.tokens.reveal.secret')}</dt>
          <dd>
            {token.secret ? (
              <SecretOnce value={token.secret} />
            ) : (
              <p
                className="rounded-lg border border-danger/30 bg-danger-subtle px-3 py-2 text-danger-text"
                role="alert"
              >
                {t('access.tokens.reveal.noSecret')}
              </p>
            )}
          </dd>
        </div>
      </dl>

      {token.grant?.status === 'granted' && (
        <p className="text-control text-success-text" data-testid="token-grant-status" data-status="granted">
          {t('access.tokens.reveal.granted', { role: token.grant.role, project: token.grant.project })}
        </p>
      )}
      {token.grant?.status === 'failed' && (
        <p
          className="flex items-start gap-2 rounded-lg border border-warning/30 bg-warning-subtle px-3 py-2 text-control text-warning-text"
          role="alert"
          data-testid="token-grant-status"
          data-status="failed"
        >
          <TriangleAlertIcon className="mt-0.5 size-4 shrink-0" aria-hidden />
          {t('access.tokens.reveal.grantFailed', { detail: token.grant.detail })}
        </p>
      )}

      <section className="space-y-3">
        <h3 className="text-sm font-medium text-foreground">{t('access.tokens.connect.title')}</h3>
        <ConnectSteps
          tenantId={tenantId}
          clientId={token.clientId}
          tokenUrl={tokenEndpoint(env.oidcBaseUrl, realm)}
          mcpUrl={env.mcpUrl}
        />
      </section>

      <div className="flex items-center gap-2 border-t pt-4">
        <Button
          onClick={() => void navigate({ to: accessHref.token(tenantId, token.kind, token.clientId) })}
          data-testid="token-reveal-done"
        >
          {t('access.tokens.reveal.done')}
        </Button>
        <span className="text-2xs text-muted-foreground">{t('access.tokens.reveal.doneHint')}</span>
      </div>
    </div>
  );
}

/**
 * The secret, in clear text ONCE, with the warning that goes with it. Shared with the tenant SCIM token
 * (`scim/scim-section.tsx`), which passes its own test id and warning.
 */
export function SecretOnce({
  value,
  testId = 'token-secret',
  warning,
}: {
  value: string;
  testId?: string;
  /** Already translated text; by default, that of an agent or API token. */
  warning?: string;
}) {
  const { t } = useTranslation();
  const [copied, setCopied] = useState(false);
  const copy = async () => {
    try {
      await navigator.clipboard.writeText(value);
      setCopied(true);
      toast.success(t('access.common.copied'));
    } catch {
      toast.error(t('access.common.copyFailed'));
    }
  };
  return (
    <div className="space-y-2">
      <div className="flex items-center gap-2 rounded-lg border border-warning/30 bg-warning-subtle px-3 py-2">
        <code className="min-w-0 flex-1 font-mono text-xs break-all text-foreground" data-testid={testId}>
          {value}
        </code>
        <Button
          type="button"
          variant="outline"
          size="sm"
          onClick={() => void copy()}
          data-testid={`${testId}-copy`}
        >
          {copied ? <CheckIcon className="text-success" /> : <CopyIcon />}
          {t('access.tokens.reveal.copySecret')}
        </Button>
      </div>
      <p className="flex items-center gap-1.5 text-2xs text-warning-text">
        <TriangleAlertIcon className="size-3.5" aria-hidden />
        {warning ?? t('access.tokens.reveal.once')}
      </p>
    </div>
  );
}

/**
 * Plug in an agent: 1. an access token (`client_credentials` exchange), 2. `claude mcp add`.
 * Shared by the creation screen and the summary of a token: no secret inside.
 */
export function ConnectSteps({
  tenantId,
  clientId,
  tokenUrl,
  mcpUrl,
}: {
  tenantId: string;
  clientId: string;
  tokenUrl: string;
  mcpUrl: string;
}) {
  const { t } = useTranslation();
  return (
    <ol className="space-y-4" data-tenant={tenantId}>
      <li className="space-y-2">
        <p className="text-control text-foreground">{t('access.tokens.connect.step1')}</p>
        <Snippet code={accessTokenCommand(tokenUrl, clientId)} testId="token-command" />
        <p className="text-2xs text-muted-foreground">{t('access.tokens.connect.step1Hint')}</p>
      </li>
      <li className="space-y-2">
        <p className="text-control text-foreground">{t('access.tokens.connect.step2')}</p>
        {mcpUrl ? (
          <Snippet code={claudeMcpAddCommand(mcpUrl)} testId="token-mcp-add" />
        ) : (
          <p className="text-2xs text-muted-foreground">{t('access.tokens.connect.noMcp')}</p>
        )}
        <p className="text-2xs text-muted-foreground">{t('access.tokens.connect.step2Hint')}</p>
      </li>
    </ol>
  );
}
