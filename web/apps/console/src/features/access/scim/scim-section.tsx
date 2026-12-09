// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { BanIcon, FolderSyncIcon, KeyRoundIcon, RotateCwIcon, TriangleAlertIcon } from 'lucide-react';
import { useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { Can, classifyError, errorDetail, ResourceState } from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Label } from '@/components/ui/label';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select';
import { Spinner } from '@/components/ui/spinner';
import { ConfirmDialog } from '@/features/security/confirm-dialog';
import { formatRelative } from '@/lib/format';
import type { ContractIdentityProvider } from '../access-api';
import { CopyValue } from '../copy-value';
import { SecretOnce } from '../tokens/token-reveal';
import {
  disarmScim,
  linkableProviders,
  rotateScimToken,
  scimConfigurationQuery,
  scimFailure,
  scimKeys,
  scimTenantUrl,
  updateScimConfiguration,
  type ScimConfiguration,
} from './scim-api';

const NONE = '__none__';

/**
 * Section « Provisionnement SCIM » de la page des fournisseurs d'identité (ADR 0121, §6) — Tenant Administrator
 * seulement (`/tenant/admin`) : sans ce droit, la section n'existe pas (et `GET /scim/configuration` n'est pas
 * demandé). Un 403 malgré tout est dit en une ligne ; un 501 `feature_disabled` dit « désactivé sur cette
 * installation ».
 *
 * Le jeton n'est montré qu'UNE fois, dans l'état local de cette section : ni URL, ni cache, ni stockage. Ensuite,
 * seuls ses quatre derniers caractères (`token_last4`).
 */
export function ScimProvisioningSection({
  tenantId,
  providers,
}: {
  tenantId: string;
  providers: readonly ContractIdentityProvider[] | undefined;
}) {
  return (
    <Can permission="/tenant/admin" resource={{ type: 'tenant', id: tenantId }}>
      <ScimPanel tenantId={tenantId} providers={providers} />
    </Can>
  );
}

function Frame({ children, status }: { children: ReactNode; status?: ReactNode }) {
  const { t } = useTranslation();
  return (
    <section className="space-y-4 rounded-xl border bg-surface-1 p-4" data-testid="scim-section">
      <div className="space-y-1">
        <h2 className="flex flex-wrap items-center gap-2 text-caption text-muted-foreground uppercase">
          <FolderSyncIcon className="size-3.5" aria-hidden />
          {t('access.scim.title')}
          {status}
        </h2>
        <p className="max-w-3xl text-control text-muted-foreground">{t('access.scim.description')}</p>
      </div>
      {children}
    </section>
  );
}

function ScimPanel({
  tenantId,
  providers,
}: {
  tenantId: string;
  providers: readonly ContractIdentityProvider[] | undefined;
}) {
  const { t } = useTranslation();
  const configuration = useQuery(scimConfigurationQuery(tenantId));

  if (configuration.isPending)
    return (
      <Frame>
        <ResourceState kind="loading" rows={2} />
      </Frame>
    );
  if (configuration.error) {
    const kind = classifyError(configuration.error);
    if (kind === 'unavailable')
      return (
        <Frame>
          <p className="text-control text-muted-foreground" data-testid="scim-disabled">
            <span className="font-medium text-foreground">{t('access.scim.disabled.title')}</span>
            {' — '}
            {t('access.scim.disabled.description')}
          </p>
        </Frame>
      );
    if (kind === 'forbidden')
      return (
        <Frame>
          <p className="text-control text-muted-foreground" data-testid="scim-forbidden">
            {t('access.scim.forbidden')}
          </p>
        </Frame>
      );
    return (
      <Frame>
        <ResourceState kind={kind} detail={errorDetail(configuration.error)} error={configuration.error} />
      </Frame>
    );
  }
  return (
    <ScimConfigurationView tenantId={tenantId} configuration={configuration.data} providers={providers} />
  );
}

function Fact({ label, children, testId }: { label: string; children: ReactNode; testId: string }) {
  return (
    <div className="min-w-0 space-y-1" data-testid={testId}>
      <dt className="text-caption text-muted-foreground uppercase">{label}</dt>
      <dd className="text-body text-foreground">{children}</dd>
    </div>
  );
}

function ScimConfigurationView({
  tenantId,
  configuration,
  providers,
}: {
  tenantId: string;
  configuration: ScimConfiguration;
  providers: readonly ContractIdentityProvider[] | undefined;
}) {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const key = scimKeys.configuration(tenantId);
  const now = new Date();
  // Le jeton, en clair, le temps d'UN affichage : jamais dans le cache (la mutation ne rend que la configuration).
  const [revealed, setRevealed] = useState<string | undefined>(undefined);
  const [confirm, setConfirm] = useState<'rotate' | 'disarm' | undefined>(undefined);
  const armed = configuration.armed;

  const rotate = useMutation({
    mutationFn: async () => {
      const result = await rotateScimToken();
      setRevealed(result.token);
      return result.configuration;
    },
    gcTime: 0,
    onSuccess: (next) => {
      setConfirm(undefined);
      queryClient.setQueryData(key, next);
      toast.success(armed ? t('access.scim.token.rotated') : t('access.scim.token.created'));
    },
    onError: (error) => {
      setConfirm(undefined);
      toast.error(scimFailure(t, error));
    },
  });

  const disarm = useMutation({
    mutationFn: disarmScim,
    gcTime: 0,
    onSuccess: async () => {
      setConfirm(undefined);
      setRevealed(undefined);
      toast.success(t('access.scim.disarm.done'));
      await queryClient.invalidateQueries({ queryKey: key });
    },
    onError: (error) => {
      setConfirm(undefined);
      toast.error(scimFailure(t, error));
    },
  });

  const link = useMutation({
    mutationFn: (identityProviderId: string | null) => updateScimConfiguration(identityProviderId),
    gcTime: 0,
    onSuccess: (next) => {
      queryClient.setQueryData(key, next);
      toast.success(t('access.scim.link.saved'));
    },
    onError: (error) => toast.error(scimFailure(t, error)),
  });

  const linkable = linkableProviders(providers);
  const linked = configuration.identity_provider_id;
  // Un IdP lié puis retiré de la liste reste nommé : la valeur courante a toujours son entrée.
  const options = [
    ...linkable.map((provider) => ({ value: provider.id ?? '', label: provider.name ?? provider.id ?? '' })),
    ...(linked && !linkable.some((provider) => provider.id === linked)
      ? [{ value: linked, label: linked }]
      : []),
  ];
  const url = scimTenantUrl(configuration, window.location.origin);
  const busy = rotate.isPending || disarm.isPending;

  return (
    <Frame
      status={
        <Badge
          variant={armed ? 'success' : 'secondary'}
          className="normal-case"
          data-testid="scim-state"
          data-armed={armed ? 'true' : 'false'}
        >
          {armed ? t('access.scim.states.armed') : t('access.scim.states.disarmed')}
        </Badge>
      }
    >
      <dl className="grid gap-4 md:grid-cols-[minmax(0,2fr)_minmax(0,1fr)_minmax(0,1fr)]">
        <Fact label={t('access.scim.facts.url')} testId="scim-url">
          <CopyValue value={url} label={t('access.scim.facts.url')} testId="scim-url-value" />
        </Fact>
        <Fact label={t('access.scim.facts.token')} testId="scim-token">
          {armed && configuration.token_last4 ? (
            <span className="space-x-2">
              <span
                className="font-mono text-table"
                title={t('access.scim.facts.tokenMasked', { last4: configuration.token_last4 })}
                data-testid="scim-token-last4"
              >
                {`••••${configuration.token_last4}`}
              </span>
              {configuration.token_rotated && (
                <span className="text-2xs text-muted-foreground">
                  {t('access.scim.facts.rotated', {
                    when: formatRelative(new Date(configuration.token_rotated), now, i18n.language),
                  })}
                </span>
              )}
            </span>
          ) : (
            <span className="text-control text-muted-foreground">{t('access.scim.facts.tokenNone')}</span>
          )}
        </Fact>
        <Fact label={t('access.scim.facts.lastUsed')} testId="scim-last-used">
          <span className="text-control text-muted-foreground">
            {configuration.last_used
              ? formatRelative(new Date(configuration.last_used), now, i18n.language)
              : t('access.scim.facts.neverUsed')}
          </span>
        </Fact>
      </dl>

      {revealed && (
        <div className="space-y-2 rounded-lg border bg-background p-3" data-testid="scim-token-reveal">
          <p className="text-control font-medium text-foreground">{t('access.scim.token.revealTitle')}</p>
          <SecretOnce value={revealed} testId="scim-token-secret" warning={t('access.scim.token.once')} />
          <Button
            variant="outline"
            size="sm"
            onClick={() => setRevealed(undefined)}
            data-testid="scim-token-done"
          >
            {t('access.scim.token.done')}
          </Button>
        </div>
      )}

      <div className="flex flex-wrap items-center gap-2">
        <Button
          size="sm"
          variant={armed ? 'outline' : 'default'}
          disabled={busy}
          onClick={() => (armed ? setConfirm('rotate') : rotate.mutate())}
          data-testid="scim-rotate"
        >
          {rotate.isPending ? (
            <Spinner />
          ) : armed ? (
            <RotateCwIcon aria-hidden />
          ) : (
            <KeyRoundIcon aria-hidden />
          )}
          {armed ? t('access.scim.token.rotate') : t('access.scim.token.create')}
        </Button>
        {armed && (
          <Button
            size="sm"
            variant="outline"
            className="text-danger-text"
            disabled={busy}
            onClick={() => setConfirm('disarm')}
            data-testid="scim-disarm"
          >
            <BanIcon aria-hidden />
            {t('access.scim.disarm.action')}
          </Button>
        )}
      </div>

      <div className="max-w-xl space-y-1.5">
        <Label htmlFor="scim-identity-provider" className="text-caption text-muted-foreground uppercase">
          {t('access.scim.link.label')}
        </Label>
        <div className="flex items-center gap-2">
          <Select
            value={linked ?? NONE}
            disabled={link.isPending}
            onValueChange={(value) => link.mutate(value === NONE ? null : value)}
          >
            <SelectTrigger
              id="scim-identity-provider"
              size="sm"
              className="min-w-64"
              data-testid="scim-identity-provider"
            >
              <SelectValue />
            </SelectTrigger>
            <SelectContent>
              <SelectItem value={NONE}>{t('access.scim.link.none')}</SelectItem>
              {options.map((option) => (
                <SelectItem key={option.value} value={option.value}>
                  {option.label}
                </SelectItem>
              ))}
            </SelectContent>
          </Select>
          {link.isPending && <Spinner />}
        </div>
        <p className="text-2xs text-muted-foreground">{t('access.scim.link.help')}</p>
        {!linked && (
          <p
            className="flex items-start gap-1.5 text-2xs text-warning-text"
            data-testid="scim-identity-provider-none"
          >
            <TriangleAlertIcon className="mt-px size-3.5 shrink-0" aria-hidden />
            {t('access.scim.link.noneWarning')}
          </p>
        )}
      </div>

      <section className="space-y-2 border-t pt-4" data-testid="scim-entra">
        <h3 className="text-sm font-medium text-foreground">{t('access.scim.entra.title')}</h3>
        <ol className="max-w-3xl list-decimal space-y-1.5 pl-5 text-control text-muted-foreground">
          <li>{t('access.scim.entra.steps.app')}</li>
          <li>{t('access.scim.entra.steps.provisioning')}</li>
          <li>{t('access.scim.entra.steps.credentials')}</li>
          <li>{t('access.scim.entra.steps.mapping')}</li>
          <li>{t('access.scim.entra.steps.scope')}</li>
        </ol>
      </section>

      <ConfirmDialog
        open={confirm === 'rotate'}
        onOpenChange={(open) => setConfirm(open ? 'rotate' : undefined)}
        title={t('access.scim.token.rotateTitle')}
        description={t('access.scim.token.rotateConfirm')}
        confirmLabel={t('access.scim.token.rotate')}
        pending={rotate.isPending}
        onConfirm={() => rotate.mutate()}
        testId="scim-rotate-dialog"
      />
      <ConfirmDialog
        open={confirm === 'disarm'}
        onOpenChange={(open) => setConfirm(open ? 'disarm' : undefined)}
        title={t('access.scim.disarm.title')}
        description={t('access.scim.disarm.confirm')}
        confirmLabel={t('access.scim.disarm.action')}
        pending={disarm.isPending}
        onConfirm={() => disarm.mutate()}
        testId="scim-disarm-dialog"
      />
    </Frame>
  );
}
