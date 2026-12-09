// SPDX-License-Identifier: Apache-2.0
import type { ApiError } from '@graal/api';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { FingerprintIcon, InfoIcon, PlusIcon } from 'lucide-react';
import type { TFunction } from 'i18next';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { useSession } from '@/auth/auth-store';
import {
  asPage,
  PageHeader,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  type DetailTab,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { DefinitionList, DefinitionRow } from '@/features/data/definition';
import { runtimeEnv } from '@/lib/env';
import { formatRelative } from '@/lib/format';
import {
  accessHref,
  accessKeys,
  brokerRedirectUri,
  createIdentityProvider,
  deleteIdentityProvider,
  identityProviderQuery,
  identityProvidersQuery,
  patchIdentityProvider,
  type ContractIdentityProvider,
} from '../access-api';
import {
  asIdentityProviderType,
  IDENTITY_PROVIDER_METADATA,
  identityProviderCreateSchema,
  identityProviderDefaults,
  identityProviderEditSchema,
  identityProviderEditValues,
  identityProviderFamily,
  identityProviderFields,
  toIdentityProviderCreatePayload,
  toIdentityProviderEditPayload,
} from '../access-forms';
import { EphemeralMutations } from '../ephemeral-mutations';
import { IDENTITY_PROVIDER_TABS, type IdentityProviderTab } from '../access-tabs';
import { CopyValue } from '../copy-value';
import { DeleteAction } from '../delete-action';
import { ScimProvisioningSection } from '../scim/scim-section';

/**
 * Fournisseurs d'identité (porting README #12-14) — la fédération d'annuaire du realm Keycloak du
 * tenant, déclencheur d'achat côté DSI. `client_secret` se saisit à la création et ne se relit
 * jamais (le backend le rend pourtant, non scellé : revue RT-17).
 *
 * F8.8 (2026-10-10) : OIDC générique, SAML 2.0 et annuaires LDAP / Active Directory en plus des
 * fournisseurs sociaux ; la configuration propre au type part dans `metadata` (clés exactes du
 * backend), affichée au détail — jamais le secret ni le mot de passe de liaison. Un refus
 * `400 IDENTITY_PROVIDER_INVALID` (clé inconnue, URL invalide, liaison refusée par l'annuaire) arrive
 * au bandeau du formulaire avec le message du backend, et sur le champ qu'il nomme.
 *
 * L'URI de redirection à déclarer chez le fournisseur est `<keycloak>/realms/<realm>/broker/<id>/endpoint` :
 * l'adaptateur Keycloak prend l'`id` du fournisseur comme alias
 * (`KeycloakRemoteIdentityProviderRegistryAdapter#createInternalIdentityProvider`).
 */
const typeLabel = (type: string | undefined, t: TFunction) => {
  const known = asIdentityProviderType(type);
  return known ? t(`access.identityProviders.types.${known}`) : (type ?? '—');
};

/** Clé de `metadata` → champ du formulaire, toutes familles (pour placer l'erreur du serveur). */
const FIELD_OF_METADATA: Record<string, string> = Object.fromEntries(
  Object.values(IDENTITY_PROVIDER_METADATA).flatMap((map) =>
    Object.entries(map).map(([field, key]) => [key, field]),
  ),
);

/**
 * `400 IDENTITY_PROVIDER_INVALID` : le message du backend nomme le problème (« metadata.sso_url must
 * be an absolute http or https URL », « LDAP bind refused… ») — il va sur le champ qu'il nomme, et
 * le bandeau du formulaire le répète.
 */
function identityProviderServerErrors(error: ApiError): { fields?: Record<string, string> } {
  if (error.code !== 'IDENTITY_PROVIDER_INVALID') return {};
  const body = (typeof error.body === 'object' && error.body !== null ? error.body : {}) as {
    message?: unknown;
    reason?: unknown;
  };
  const message = [body.reason, body.message].find((value): value is string => typeof value === 'string');
  if (!message) return {};
  const key = /metadata\.([a-z_]+)/u.exec(message)?.[1];
  const field = key ? FIELD_OF_METADATA[key] : undefined;
  return field ? { fields: { [field]: message } } : {};
}

/** Libellé d'une clé de `metadata` : celui du champ du formulaire quand il en a un, sinon la clé. */
function metadataLabel(key: string, t: TFunction): string {
  const field = FIELD_OF_METADATA[key];
  return field ? t(`access.identityProviders.fields.${field as 'discoveryUrl'}`) : key;
}

/** Ce qui ne s'affiche jamais, même si le backend le rendait dans `metadata`. */
const SECRET_LIKE = /secret|credential|password|token$/iu;

export function IdentityProvidersPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const providers = useQuery(identityProvidersQuery(tenantId));
  const now = new Date();

  const columns: ListColumn<ContractIdentityProvider>[] = [
    {
      id: 'name',
      header: t('access.identityProviders.columns.name'),
      sortValue: (provider) => provider.name ?? '',
      cell: (provider) => (
        <span className="inline-flex items-center gap-2">
          <FingerprintIcon className="size-3.5 shrink-0 text-muted-foreground" aria-hidden />
          <span className="font-medium text-foreground">{provider.name ?? provider.id}</span>
        </span>
      ),
    },
    {
      id: 'type',
      header: t('access.identityProviders.columns.type'),
      sortValue: (provider) => provider.type ?? '',
      cell: (provider) => <Badge variant="secondary">{typeLabel(provider.type, t)}</Badge>,
    },
    {
      id: 'clientId',
      header: t('access.identityProviders.columns.clientId'),
      cell: (provider) => (
        <span className="block max-w-72 truncate font-mono text-xs text-muted-foreground">
          {provider.client_id ?? '—'}
        </span>
      ),
    },
    {
      id: 'created',
      header: t('access.identityProviders.columns.created'),
      align: 'end',
      className: 'whitespace-nowrap',
      headClassName: 'whitespace-nowrap',
      sortValue: (provider) => provider.created ?? '',
      cell: (provider) => (
        <span className="text-muted-foreground">
          {provider.created ? formatRelative(new Date(provider.created), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];

  // La liste, puis le provisionnement SCIM du locataire (ADR 0121, §6 ; administrateur seulement).
  return (
    <div className="flex h-full min-h-0 flex-col overflow-y-auto">
      <div className="shrink-0">
        <ResourceListPage<ContractIdentityProvider>
          title={t('access.identityProviders.title')}
          description={t('access.identityProviders.subtitle', { tenant: tenantId })}
          state={{ isPending: providers.isPending, error: providers.error, data: asPage(providers.data) }}
          columns={columns}
          rowKey={(provider) => provider.id ?? provider.name ?? ''}
          rowHref={(provider) =>
            provider.id ? accessHref.identityProvider(tenantId, provider.id) : undefined
          }
          search={{
            placeholder: t('access.identityProviders.searchPlaceholder'),
            text: (provider) => `${provider.name ?? ''} ${provider.type ?? ''} ${provider.client_id ?? ''}`,
          }}
          defaultSort={{ columnId: 'name', direction: 'asc' }}
          pagination={{ mode: 'client', size: 20 }}
          primaryAction={{
            label: t('access.identityProviders.new'),
            icon: PlusIcon,
            to: `${accessHref.identityProviders(tenantId)}/new`,
            permission: '/identity-provider/create',
            resource: { type: 'tenant', id: tenantId },
          }}
          empty={{
            title: t('access.identityProviders.empty.title'),
            description: t('access.identityProviders.empty.description'),
          }}
          testId="identity-providers-list"
        />
      </div>
      <div className="px-6 pt-2 pb-8">
        <ScimProvisioningSection tenantId={tenantId} providers={providers.data} />
      </div>
    </div>
  );
}

export function IdentityProviderCreatePage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const create = useMutation({
    mutationFn: (payload: ReturnType<typeof toIdentityProviderCreatePayload>) =>
      createIdentityProvider(payload),
    gcTime: 0,
    onSuccess: async (provider) => {
      toast.success(t('access.identityProviders.created', { name: provider.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: accessKeys.identityProviders(tenantId) });
      await navigate({
        to: provider.id
          ? accessHref.identityProvider(tenantId, provider.id)
          : accessHref.identityProviders(tenantId),
      });
    },
  });
  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader
        title={t('access.identityProviders.newTitle')}
        description={t('access.identityProviders.newSubtitle')}
      />
      <EphemeralMutations>
        <ResourceForm
          mode="create"
          schema={identityProviderCreateSchema}
          fields={identityProviderFields(t, 'create')}
          initialValues={identityProviderDefaults()}
          toPayload={toIdentityProviderCreatePayload}
          mapServerError={identityProviderServerErrors}
          onCreate={(payload) =>
            create.mutateAsync(payload as ReturnType<typeof toIdentityProviderCreatePayload>)
          }
          onCancel={() => void navigate({ to: accessHref.identityProviders(tenantId) })}
          permission={{ permission: '/identity-provider/create', resource: { type: 'tenant', id: tenantId } }}
          testId="identity-provider-form"
        />
      </EphemeralMutations>
    </div>
  );
}

export function IdentityProviderDetailPage({
  tenantId,
  identityProviderId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  identityProviderId: string;
  tab: IdentityProviderTab;
  onTabChange: (tab: IdentityProviderTab) => void;
}) {
  const { t } = useTranslation();
  const provider = useQuery(identityProviderQuery(tenantId, identityProviderId));
  const name = provider.data?.name ?? identityProviderId;
  const resource = { type: 'identity-provider', id: identityProviderId };

  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('access.identityProviders.detail.tabs.summary'),
      content: () => <SummaryTab tenantId={tenantId} provider={provider.data} />,
    },
    {
      id: 'definition',
      label: t('access.identityProviders.detail.tabs.definition'),
      permission: '/identity-provider/edit',
      resource,
      content: () => (provider.data ? <DefinitionTab tenantId={tenantId} provider={provider.data} /> : null),
    },
  ];

  return (
    <ResourceDetailPage
      title={name}
      description={typeLabel(provider.data?.type, t)}
      backTo={accessHref.identityProviders(tenantId)}
      state={{
        isPending: provider.isPending,
        error: provider.error,
        found: !provider.isSuccess || Boolean(provider.data?.id),
      }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(IDENTITY_PROVIDER_TABS.parse(next))}
      actions={
        <DeleteAction
          label={t('access.identityProviders.detail.delete')}
          confirm={t('access.identityProviders.detail.confirmDelete', { name })}
          deleted={t('access.identityProviders.detail.deleted', { name })}
          // `IdentityProviderManager#deleteIdentityProviderById` exige `/identity-provider/edit`
          // (et non `/delete`) : la console garde le geste avec la chaîne que le backend vérifie.
          permission="/identity-provider/edit"
          resource={resource}
          remove={() => deleteIdentityProvider(identityProviderId)}
          invalidate={[accessKeys.identityProviders(tenantId)]}
          backTo={accessHref.identityProviders(tenantId)}
          testId="identity-provider-delete"
        />
      }
      testId="identity-provider-detail"
    />
  );
}

function SummaryTab({
  tenantId,
  provider,
}: {
  tenantId: string;
  provider: ContractIdentityProvider | undefined;
}) {
  const { t, i18n } = useTranslation();
  const session = useSession();
  if (!provider?.id) return null;
  const redirect = brokerRedirectUri(runtimeEnv().oidcBaseUrl, session?.realm ?? tenantId, provider.id);
  const family = identityProviderFamily(provider.type);
  const directory = family === 'directory';
  const configuration = Object.entries(provider.metadata ?? {}).filter(
    ([key, value]) => !SECRET_LIKE.test(key) && value !== null && value !== undefined && String(value) !== '',
  );
  return (
    <div className="space-y-6">
      <DefinitionList testId="identity-provider-summary">
        <DefinitionRow label={t('access.identityProviders.fields.type')}>
          <Badge variant="secondary">{typeLabel(provider.type, t)}</Badge>
        </DefinitionRow>
        {family !== 'saml' && (
          <DefinitionRow
            label={t(
              directory
                ? 'access.identityProviders.fields.bindDn'
                : 'access.identityProviders.fields.clientId',
            )}
          >
            <span className="font-mono text-xs">{provider.client_id ?? '—'}</span>
          </DefinitionRow>
        )}
        {family !== 'saml' && (
          <DefinitionRow
            label={t(
              directory
                ? 'access.identityProviders.fields.bindCredential'
                : 'access.identityProviders.fields.clientSecret',
            )}
          >
            <span className="text-muted-foreground" data-testid="identity-provider-secret">
              {t('access.common.neverShown')}
            </span>
          </DefinitionRow>
        )}
        <DefinitionRow label={t('access.common.identifier')}>
          <span className="font-mono text-xs text-muted-foreground">{provider.id}</span>
        </DefinitionRow>
        <DefinitionRow label={t('access.common.description')}>
          <span className="text-muted-foreground">{provider.description ?? '—'}</span>
        </DefinitionRow>
        <DefinitionRow label={t('access.common.created')}>
          <span className="text-muted-foreground">
            {provider.created ? formatRelative(new Date(provider.created), new Date(), i18n.language) : '—'}
          </span>
        </DefinitionRow>
      </DefinitionList>
      <section className="space-y-2" data-testid="identity-provider-configuration">
        <h3 className="text-sm font-medium text-foreground">
          {t('access.identityProviders.detail.configuration')}
        </h3>
        {configuration.length === 0 ? (
          <p className="text-2xs text-muted-foreground">
            {t('access.identityProviders.detail.configurationEmpty')}
          </p>
        ) : (
          <DefinitionList>
            {configuration.map(([key, value]) => (
              <DefinitionRow key={key} label={metadataLabel(key, t)}>
                {key === 'signing_certificate' ? (
                  <span
                    className="inline-block max-h-24 max-w-full overflow-hidden text-left font-mono text-2xs text-muted-foreground"
                    title={String(value)}
                    data-metadata-key={key}
                  >
                    {String(value).slice(0, 96)}
                    {String(value).length > 96 ? '…' : ''}
                  </span>
                ) : (
                  <span className="font-mono text-xs" data-metadata-key={key}>
                    {typeof value === 'object' ? JSON.stringify(value) : String(value)}
                  </span>
                )}
              </DefinitionRow>
            ))}
          </DefinitionList>
        )}
      </section>
      {directory ? (
        <p className="flex max-w-2xl items-start gap-2 rounded-lg border bg-surface-1 px-3 py-2 text-control text-muted-foreground">
          <InfoIcon className="mt-0.5 size-4 shrink-0" aria-hidden />
          {t('access.identityProviders.detail.federationNote')}
        </p>
      ) : (
        <section className="space-y-1.5">
          <h3 className="text-sm font-medium text-foreground">
            {t('access.identityProviders.detail.redirectUri')}
          </h3>
          <CopyValue
            value={redirect}
            label={t('access.identityProviders.detail.redirectUri')}
            testId="identity-provider-redirect"
          />
          <p className="text-2xs text-muted-foreground">
            {t('access.identityProviders.detail.redirectUriHelp')}
          </p>
        </section>
      )}
      <p className="flex max-w-2xl items-start gap-2 rounded-lg border bg-surface-1 px-3 py-2 text-control text-muted-foreground">
        <InfoIcon className="mt-0.5 size-4 shrink-0" aria-hidden />
        {t('access.identityProviders.detail.credentialsNote')}
      </p>
    </div>
  );
}

/**
 * Nom, description, identifiant (ou DN de liaison), secret (écriture seule, vide = inchangé) et
 * configuration de la famille du type : `IdentityProviderManager#updateIdentityProvider` reporte à
 * Keycloak ce qui change (depuis le 2026-10-05, configuration comprise depuis F8.8) et refuse un type
 * changé. Formulaire à valeur secrète : dans `EphemeralMutations`, mutation en `gcTime: 0`.
 */
function DefinitionTab({ tenantId, provider }: { tenantId: string; provider: ContractIdentityProvider }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const save = useMutation({
    mutationFn: (operations: Parameters<typeof patchIdentityProvider>[1]) =>
      patchIdentityProvider(provider.id ?? '', operations),
    gcTime: 0,
    onSuccess: async () => {
      toast.success(t('access.common.saved'));
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: accessKeys.identityProvider(tenantId, provider.id ?? '') }),
        queryClient.invalidateQueries({ queryKey: accessKeys.identityProviders(tenantId) }),
      ]);
    },
  });
  return (
    <div className="max-w-3xl">
      <EphemeralMutations>
        <ResourceForm
          mode="edit"
          original={provider}
          schema={identityProviderEditSchema}
          fields={identityProviderFields(t, 'edit', provider.type)}
          initialValues={identityProviderEditValues(provider)}
          toPayload={(values) => toIdentityProviderEditPayload(provider as Record<string, unknown>, values)}
          onPatch={(operations) => save.mutateAsync(operations)}
          mapServerError={identityProviderServerErrors}
          testId="identity-provider-definition"
        />
      </EphemeralMutations>
    </div>
  );
}
