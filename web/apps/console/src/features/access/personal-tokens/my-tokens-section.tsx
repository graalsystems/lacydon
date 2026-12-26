// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useId, useState, type FormEvent, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { classifyError, errorDetail, ResourceState } from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Spinner } from '@/components/ui/spinner';
import { SecretOnce } from '../tokens/token-reveal';
import {
  createOwnToken,
  longestLifetime,
  ownTokensQuery,
  personalTokenFailure,
  personalTokenKeys,
  QUERY_SCOPE,
  revokeOwnToken,
} from './personal-tokens-api';
import { StaleList, TokenList } from './token-list';

const DEFAULT_DAYS = 30;

/** A value just created, IN MEMORY only, until the person says they have it. */
type Shown = { name: string; value: string };

/**
 * "My tokens" of the page opened from the account menu. Nothing at all while the answer is unknown, nor when
 * the installation has the feature off (501 `feature_disabled`).
 *
 * The value is held HERE, above everything that depends on the list: whatever a later read of the list answers,
 * it stays on screen. Leaving the page loses it, and the text next to it says so.
 */
export function MyTokensSection({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const tokens = useQuery(ownTokensQuery(tenantId));
  const [shown, setShown] = useState<Shown>();

  if (!shown && !tokens.data) {
    if (!tokens.error) return null;
    const kind = classifyError(tokens.error);
    if (kind === 'unavailable') return null;
    return (
      <Frame>
        {kind === 'forbidden' ? (
          <p className="text-control text-muted-foreground" data-testid="personal-tokens-forbidden">
            {t('personalTokens.errors.browserOnly')}
          </p>
        ) : (
          <ResourceState kind={kind} detail={errorDetail(tokens.error)} error={tokens.error} />
        )}
      </Frame>
    );
  }
  return (
    <Frame>
      {shown ? (
        <CreatedToken shown={shown} onDone={() => setShown(undefined)} />
      ) : (
        <CreateToken tenantId={tenantId} onCreated={setShown} />
      )}
      {tokens.error && <StaleList error={tokens.error} />}
      {tokens.data && (
        <TokenList
          tokens={tokens.data}
          revoke={revokeOwnToken}
          invalidate={personalTokenKeys.own(tenantId)}
        />
      )}
    </Frame>
  );
}

function Frame({ children }: { children: ReactNode }) {
  const { t } = useTranslation();
  const id = useId();
  return (
    <section
      aria-labelledby={id}
      className="space-y-4 rounded-xl border bg-surface-1 px-4 py-4"
      data-testid="personal-tokens"
    >
      <div className="space-y-1">
        <h2 id={id} className="text-body font-semibold text-foreground">
          {t('personalTokens.title')}
        </h2>
        <p className="text-control text-muted-foreground">{t('personalTokens.description')}</p>
      </div>
      {children}
    </section>
  );
}

function CreatedToken({ shown, onDone }: { shown: Shown; onDone: () => void }) {
  const { t } = useTranslation();
  return (
    <div className="space-y-3" data-testid="personal-token-created">
      <p className="text-control font-medium text-foreground">
        {t('personalTokens.created', { name: shown.name })}
      </p>
      <SecretOnce value={shown.value} testId="personal-token-value" warning={t('personalTokens.shownOnce')} />
      <Button type="button" size="sm" onClick={onDone} data-testid="personal-token-done">
        {t('personalTokens.done')}
      </Button>
    </div>
  );
}

function CreateToken({ tenantId, onCreated }: { tenantId: string; onCreated: (shown: Shown) => void }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const nameId = useId();
  const daysId = useId();
  const [name, setName] = useState('');
  const [days, setDays] = useState(String(DEFAULT_DAYS));
  // Known once a longer lifetime was refused, and kept while the person corrects it.
  const [longest, setLongest] = useState<number>();
  const create = useMutation({
    onError: (error) => setLongest((known) => longestLifetime(error) ?? known),
    mutationFn: async () => {
      const created = await createOwnToken({
        name: name.trim(),
        scopes: [QUERY_SCOPE],
        days: Number(days),
      });
      // the value goes to local state from here: it never becomes the data of the mutation
      onCreated({ name: created.name, value: created.token });
    },
    gcTime: 0,
    onSuccess: async () => {
      await queryClient.invalidateQueries({ queryKey: personalTokenKeys.own(tenantId) });
    },
  });
  const valid = name.trim().length > 0 && Number.isInteger(Number(days)) && Number(days) >= 1;
  const submit = (event: FormEvent) => {
    event.preventDefault();
    if (valid && !create.isPending) create.mutate();
  };

  return (
    <form className="flex flex-wrap items-end gap-3" onSubmit={submit} data-testid="personal-token-form">
      <div className="min-w-48 flex-1 space-y-1">
        <Label htmlFor={nameId}>{t('personalTokens.name')}</Label>
        <Input
          id={nameId}
          value={name}
          maxLength={100}
          autoComplete="off"
          onChange={(event) => setName(event.target.value)}
          data-testid="personal-token-name"
        />
      </div>
      <div className="w-28 space-y-1">
        <Label htmlFor={daysId}>{t('personalTokens.days')}</Label>
        <Input
          id={daysId}
          type="number"
          min={1}
          max={longest}
          aria-describedby={longest ? `${daysId}-longest` : undefined}
          step={1}
          value={days}
          onChange={(event) => setDays(event.target.value)}
          data-testid="personal-token-days"
        />
      </div>
      <Button type="submit" disabled={!valid || create.isPending} data-testid="personal-token-create">
        {create.isPending && <Spinner />}
        {t('personalTokens.create')}
      </Button>
      <p className="w-full text-2xs text-muted-foreground">{t('personalTokens.scopeHint')}</p>
      {longest !== undefined && (
        <p
          id={`${daysId}-longest`}
          className="w-full text-2xs text-muted-foreground"
          data-testid="personal-token-longest"
        >
          {t('personalTokens.longest', { count: longest })}
        </p>
      )}
      {create.error && (
        <p className="w-full text-control text-danger-text" role="alert" data-testid="personal-token-error">
          {personalTokenFailure(t, create.error)}
        </p>
      )}
    </form>
  );
}
