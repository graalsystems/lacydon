// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { useId } from 'react';
import { useTranslation } from 'react-i18next';
import { Can, classifyError, errorDetail, ResourceState } from '@/components/patterns';
import { personalTokenKeys, revokeTokenOfUser, userTokensQuery } from './personal-tokens-api';
import { StaleList, TokenList } from './token-list';

/**
 * The personal tokens of a user, on their page: organization administrators only (`/tenant/admin`), names and
 * dates, and revocation. Nothing when the installation has the feature off.
 */
export function UserTokensSection({ tenantId, userId }: { tenantId: string; userId: string }) {
  return (
    <Can permission="/tenant/admin" resource={{ type: 'tenant', id: tenantId }}>
      <Panel tenantId={tenantId} userId={userId} />
    </Can>
  );
}

function Panel({ tenantId, userId }: { tenantId: string; userId: string }) {
  const { t } = useTranslation();
  const id = useId();
  const tokens = useQuery(userTokensQuery(tenantId, userId));

  if (tokens.isPending) return null;
  const kind = tokens.error && !tokens.data ? classifyError(tokens.error) : undefined;
  if (kind === 'unavailable') return null;
  return (
    <section aria-labelledby={id} className="max-w-3xl space-y-3" data-testid="user-personal-tokens">
      <div className="space-y-1">
        <h2 id={id} className="text-body font-semibold text-foreground">
          {t('personalTokens.ofUserTitle')}
        </h2>
        <p className="text-control text-muted-foreground">{t('personalTokens.ofUserDescription')}</p>
      </div>
      {kind && <ResourceState kind={kind} detail={errorDetail(tokens.error)} error={tokens.error} />}
      {tokens.error && tokens.data && <StaleList error={tokens.error} />}
      {tokens.data && (
        <TokenList
          tokens={tokens.data}
          revoke={(tokenId) => revokeTokenOfUser(userId, tokenId)}
          invalidate={personalTokenKeys.ofUser(tenantId, userId)}
        />
      )}
    </section>
  );
}
