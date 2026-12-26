// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQueryClient, type QueryKey } from '@tanstack/react-query';
import { BanIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { errorDetail } from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { formatDate } from '@/features/data/format';
import { ConfirmDialog } from '@/features/security/confirm-dialog';
import { tokenIdStart } from './token-id';
import { personalTokenFailure, tokenState, type PersonalToken } from './personal-tokens-api';

/** The list on screen is the last one that could be read: said above it, without taking it away. */
export function StaleList({ error }: { error: unknown }) {
  const { t } = useTranslation();
  return (
    <p className="text-control text-danger-text" role="alert" data-testid="personal-tokens-stale">
      {t('personalTokens.errors.stale', {
        detail: errorDetail(error) ?? t('security.common.unknownDetail'),
      })}
    </p>
  );
}

/** The tokens, as their owner or an administrator sees them, with revocation after a confirmation. */
export function TokenList({
  tokens,
  revoke,
  invalidate,
}: {
  tokens: readonly PersonalToken[];
  revoke: (tokenId: string) => Promise<unknown>;
  invalidate: QueryKey;
}) {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const [asked, setAsked] = useState<PersonalToken>();
  const now = new Date();
  const mutation = useMutation({
    mutationFn: (token: PersonalToken) => revoke(token.id),
    onSuccess: (_, token) => toast.success(t('personalTokens.revoked', { name: token.name })),
    onError: (error) => toast.error(personalTokenFailure(t, error)),
    onSettled: async () => {
      setAsked(undefined);
      await queryClient.invalidateQueries({ queryKey: invalidate });
    },
  });
  const when = (value: string | undefined) => (value ? formatDate(value, i18n.language) : '—');

  if (tokens.length === 0)
    return (
      <p className="text-control text-muted-foreground" data-testid="personal-tokens-empty">
        {t('personalTokens.empty')}
      </p>
    );
  return (
    <>
      <ul className="divide-y rounded-lg border" data-testid="personal-tokens-list">
        {tokens.map((token) => {
          const state = tokenState(token, now);
          return (
            <li
              key={token.id}
              className="flex flex-wrap items-center gap-x-4 gap-y-2 px-3 py-2"
              data-testid={`personal-token-${token.id}`}
              data-state={state}
            >
              <div className="min-w-0 flex-1 space-y-1">
                <p className="flex flex-wrap items-center gap-2 text-control text-foreground">
                  <span className="font-medium break-all">{token.name}</span>
                  <Badge variant="secondary">{t(`personalTokens.states.${state}`)}</Badge>
                  <span className="font-mono text-2xs text-muted-foreground" data-testid="personal-token-id">
                    {t('personalTokens.id', { id: tokenIdStart(token.id) })}
                  </span>
                  {token.last_four && (
                    <span className="font-mono text-2xs text-muted-foreground">
                      {t('personalTokens.endsWith', { last4: token.last_four })}
                    </span>
                  )}
                  {token.scopes?.map((scope) => (
                    <span key={scope} className="font-mono text-2xs text-muted-foreground">
                      {scope}
                    </span>
                  ))}
                </p>
                <p className="text-2xs text-muted-foreground">
                  {t('personalTokens.dates', {
                    created: when(token.created),
                    expires: when(token.expires),
                    used: token.last_used ? when(token.last_used) : t('personalTokens.never'),
                  })}
                </p>
              </div>
              {state === 'active' && (
                <Button
                  type="button"
                  variant="outline"
                  size="sm"
                  className="text-danger-text"
                  onClick={() => setAsked(token)}
                  data-testid={`personal-token-${token.id}-revoke`}
                >
                  <BanIcon />
                  {t('personalTokens.revoke')}
                </Button>
              )}
            </li>
          );
        })}
      </ul>
      <ConfirmDialog
        open={asked !== undefined}
        onOpenChange={(open) => !open && setAsked(undefined)}
        title={t('personalTokens.confirmTitle')}
        description={t('personalTokens.confirm', { name: asked?.name ?? '' })}
        confirmLabel={t('personalTokens.revoke')}
        pending={mutation.isPending}
        onConfirm={() => asked && mutation.mutate(asked)}
        testId="personal-token-revoke-dialog"
      />
    </>
  );
}
