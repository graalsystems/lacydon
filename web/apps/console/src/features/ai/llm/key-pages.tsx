// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { CheckIcon, CopyIcon, KeyRoundIcon, PlusIcon, TriangleAlertIcon, XIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { asPage, Can, ResourceForm, ResourceListPage, type ListColumn } from '@/components/patterns';
import { Snippet } from '@/components/shell/connect-agent';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { ConfirmDialog } from '@/features/security/confirm-dialog';
import { runtimeEnv } from '@/lib/env';
import { keyDefaults, keyFields, keySchema, toKeyPayload } from '../ai-forms';
import { aiProblemText } from '../ai-problem';
import { Mono, When } from '../ai-ui';
import { UsagesTab } from './llm-pages';
import {
  createLlmKey,
  llmKeys,
  llmKeysQuery,
  revokeLlmKey,
  type LlmKey,
  type LlmKeyCreated,
} from './llm-api';

/**
 * Clés d'API de la passerelle pour UN projet (`/$tenant/projects/$projectId/llm-keys`). Une clé
 * (`gk1.<locataire>.<id>.<secret>`) n'est rendue qu'UNE fois, à la création : elle vit dans l'état
 * local de `KeyReveal` le temps de la copier, jamais dans le cache de requêtes, l'URL ou le
 * stockage du navigateur. La liste ne montre que `prefix…last_four`.
 *
 * Droits : `/llm/admin` sur le projet pour lister, créer et révoquer (le backend rend 404 sinon).
 */
export function ProjectKeysPage({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const keys = useQuery(llmKeysQuery(tenantId, projectId));
  const [creating, setCreating] = useState(false);
  const [revealed, setRevealed] = useState<LlmKeyCreated | undefined>();
  const [revoking, setRevoking] = useState<LlmKey | undefined>();
  const resource = { type: 'project', id: projectId };

  const revoke = useMutation({
    mutationFn: (key: LlmKey) => revokeLlmKey(key.id),
    onSuccess: async (_, key) => {
      toast.success(t('ai.keys.revoked', { name: key.name ?? key.id }));
      await queryClient.invalidateQueries({ queryKey: llmKeys.keys(tenantId, projectId) });
    },
    onError: (error) => toast.error(aiProblemText(t, error)),
  });

  const columns: ListColumn<LlmKey>[] = [
    {
      id: 'name',
      header: t('ai.keys.columns.name'),
      sortValue: (key) => key.name ?? '',
      cell: (key) => <span className="font-medium text-foreground">{key.name ?? '—'}</span>,
    },
    {
      id: 'hint',
      header: t('ai.keys.columns.hint'),
      cell: (key) => (
        <span className="font-mono text-xs text-muted-foreground" data-testid="llm-key-hint">
          {key.prefix ?? 'gk1'}…{key.last_four ?? '????'}
        </span>
      ),
    },
    {
      id: 'status',
      header: t('ai.keys.columns.status'),
      cell: (key) =>
        key.revoked ? (
          <Badge variant="destructive">{t('ai.keys.status.revoked')}</Badge>
        ) : key.expires && Date.parse(key.expires) < Date.now() ? (
          <Badge variant="secondary">{t('ai.keys.status.expired')}</Badge>
        ) : (
          <Badge variant="success">{t('ai.keys.status.active')}</Badge>
        ),
    },
    {
      id: 'createdBy',
      header: t('ai.keys.columns.createdBy'),
      cell: (key) => <Mono>{key.created_by ?? '—'}</Mono>,
    },
    {
      id: 'created',
      header: t('ai.keys.columns.created'),
      sortValue: (key) => key.created ?? '',
      cell: (key) => <When value={key.created} />,
    },
    { id: 'expires', header: t('ai.keys.columns.expires'), cell: (key) => <When value={key.expires} /> },
    { id: 'lastUsed', header: t('ai.keys.columns.lastUsed'), cell: (key) => <When value={key.last_used} /> },
  ];

  return (
    <div className="space-y-2" data-testid="llm-keys-page">
      {(creating || revealed) && (
        <div className="px-6 pt-5">
          <section
            className="max-w-3xl space-y-4 rounded-xl border bg-surface-1 p-4"
            data-testid="llm-key-create"
          >
            {revealed ? (
              <KeyReveal
                created={revealed}
                onDone={() => {
                  setRevealed(undefined);
                  setCreating(false);
                }}
              />
            ) : (
              <>
                <div className="flex items-start justify-between gap-3">
                  <div className="space-y-1">
                    <h2 className="text-sm font-medium text-foreground">{t('ai.keys.newTitle')}</h2>
                    <p className="text-2xs text-muted-foreground">{t('ai.keys.newSubtitle')}</p>
                  </div>
                  <Button
                    variant="ghost"
                    size="icon-sm"
                    onClick={() => setCreating(false)}
                    aria-label={t('common.close')}
                  >
                    <XIcon />
                  </Button>
                </div>
                <ResourceForm
                  mode="create"
                  schema={keySchema()}
                  fields={keyFields(t)}
                  initialValues={keyDefaults()}
                  toPayload={(values) => toKeyPayload(projectId, values)}
                  submitLabel={t('ai.keys.create')}
                  // Appel direct, sans `useMutation` : la réponse (qui porte la clé) n'entre dans aucun cache.
                  onCreate={async (payload) => {
                    const created = await createLlmKey(payload as ReturnType<typeof toKeyPayload>);
                    setRevealed(created);
                    await queryClient.invalidateQueries({ queryKey: llmKeys.keys(tenantId, projectId) });
                  }}
                  permission={{ permission: '/llm/admin', resource }}
                  testId="llm-key-form"
                />
              </>
            )}
          </section>
        </div>
      )}
      <ResourceListPage<LlmKey>
        title={t('ai.keys.title')}
        description={t('ai.keys.subtitle')}
        state={{ isPending: keys.isPending, error: keys.error, data: asPage(keys.data) }}
        columns={columns}
        rowKey={(key) => key.id}
        rowActions={(key) =>
          key.revoked ? null : (
            <Can permission="/llm/admin" resource={resource} mode="disable">
              <Button
                variant="ghost"
                size="sm"
                className="text-danger-text hover:text-danger-text"
                onClick={() => setRevoking(key)}
                data-testid="llm-key-revoke"
              >
                {t('ai.keys.revoke')}
              </Button>
            </Can>
          )
        }
        defaultSort={{ columnId: 'created', direction: 'desc' }}
        primaryAction={{
          label: t('ai.keys.new'),
          icon: PlusIcon,
          onClick: () => setCreating(true),
          permission: '/llm/admin',
          resource,
        }}
        empty={{ title: t('ai.keys.empty.title'), description: t('ai.keys.empty.description') }}
        testId="llm-keys"
      />
      <div className="px-6 pb-6">
        <UsagesTab tenantId={tenantId} projectId={projectId} />
      </div>
      <ConfirmDialog
        open={revoking !== undefined}
        onOpenChange={(open) => {
          if (!open) setRevoking(undefined);
        }}
        title={t('ai.keys.revoke')}
        description={t('ai.keys.confirmRevoke', { name: revoking?.name ?? revoking?.id ?? '' })}
        confirmLabel={t('ai.keys.revoke')}
        pending={revoke.isPending}
        onConfirm={() => {
          if (revoking) revoke.mutate(revoking, { onSettled: () => setRevoking(undefined) });
        }}
        testId="llm-key-revoke-dialog"
      />
    </div>
  );
}

/** La commande d'exemple : la clé est lue sur l'entrée standard, jamais écrite dans la commande. */
export function chatCompletionsCommand(
  apiUrl: string,
  origin: string,
  tenant: string,
  model: string,
): string {
  const base = /^https?:\/\//u.test(apiUrl) ? apiUrl : `${origin}${apiUrl}`;
  return [
    'read -rs GRAAL_LLM_KEY',
    `curl -s ${base.replace(/\/+$/u, '')}/llm/v1/chat/completions \\`,
    `  -H "X-Tenant: ${tenant}" -H "Authorization: Bearer $GRAAL_LLM_KEY" \\`,
    `  -H 'Content-Type: application/json' \\`,
    `  -d '{"model":"${model}","messages":[{"role":"user","content":"Bonjour"}]}'`,
  ].join('\n');
}

/** La clé en clair, UNE fois, avec l'avertissement et la copie. Fermer l'encadré la perd. */
export function KeyReveal({ created, onDone }: { created: LlmKeyCreated; onDone: () => void }) {
  const { t } = useTranslation();
  const [copied, setCopied] = useState(false);
  const env = runtimeEnv();
  const tenant = created.key?.split('.')[1] ?? '';
  const copy = async () => {
    if (!created.key) return;
    try {
      await navigator.clipboard.writeText(created.key);
      setCopied(true);
      toast.success(t('ai.keys.reveal.copied'));
    } catch {
      toast.error(t('common.copyFailed'));
    }
  };
  return (
    <div className="space-y-4" data-testid="llm-key-reveal">
      <div className="flex items-center gap-2">
        <KeyRoundIcon className="size-4 text-success" aria-hidden />
        <p className="text-sm font-medium text-foreground">
          {t('ai.keys.reveal.title', { name: created.name ?? '' })}
        </p>
      </div>
      {created.key ? (
        <div className="space-y-2">
          <div className="flex items-center gap-2 rounded-lg border border-warning/30 bg-warning-subtle px-3 py-2">
            <code
              className="min-w-0 flex-1 font-mono text-xs break-all text-foreground"
              data-testid="llm-key-secret"
            >
              {created.key}
            </code>
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={() => void copy()}
              data-testid="llm-key-copy"
            >
              {copied ? <CheckIcon className="text-success" /> : <CopyIcon />}
              {t('ai.keys.reveal.copy')}
            </Button>
          </div>
          <p className="flex items-center gap-1.5 text-2xs text-warning-text" role="alert">
            <TriangleAlertIcon className="size-3.5" aria-hidden />
            {t('ai.keys.reveal.once')}
          </p>
        </div>
      ) : (
        <p
          className="rounded-lg border border-danger/30 bg-danger-subtle px-3 py-2 text-danger-text"
          role="alert"
        >
          {t('ai.keys.reveal.missing')}
        </p>
      )}
      <div className="space-y-2">
        <p className="text-control text-foreground">{t('ai.keys.reveal.usage')}</p>
        <Snippet
          code={chatCompletionsCommand(env.apiUrl, window.location.origin, tenant, 'mistral-small')}
          testId="llm-key-snippet"
        />
      </div>
      <div className="flex items-center gap-2 border-t pt-3">
        <Button onClick={onDone} data-testid="llm-key-done">
          {t('ai.keys.reveal.done')}
        </Button>
        <span className="text-2xs text-muted-foreground">{t('ai.keys.reveal.doneHint')}</span>
      </div>
    </div>
  );
}
