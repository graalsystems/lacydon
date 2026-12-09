// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import type { TFunction } from 'i18next';
import { CircleCheckIcon, CircleXIcon, DatabaseIcon, ShieldCheckIcon, VaultIcon } from 'lucide-react';
import { useRef, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import {
  Can,
  classifyError,
  errorDetail,
  PageHeader,
  problemDescription,
  ResourceForm,
  ResourceState,
} from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { Spinner } from '@/components/ui/spinner';
import { EphemeralMutations } from '@/features/access/ephemeral-mutations';
import { ConfirmDialog } from '@/features/security/confirm-dialog';
import {
  checkSecretStore,
  deleteSecretStore,
  isSecretStoreCode,
  migrateSecretStore,
  secretStoreKeys,
  secretStoreQuery,
  updateSecretStore,
  type MigrationTarget,
  type SecretStore,
  type SecretStoreCheck,
  type SecretStoreInput,
  type SecretStoreMigration,
} from './secret-store-api';
import {
  displayedParameters,
  offeredProviders,
  secretStoreFields,
  secretStoreSchema,
  secretStoreServerError,
  secretStoreValues,
  toSecretStoreInput,
} from './secret-store-forms';
import { EntityRef } from '@/features/references/entity-ref';

const ADMIN = { permission: '/tenant/admin' } as const;

/** Le texte d'un échec d'action : le refus nommé du coffre traduit, sinon celui des patterns. */
function secretStoreFailure(t: TFunction, error: unknown): string {
  if (error instanceof ApiError && isSecretStoreCode(error.code)) return t(`secretStore.codes.${error.code}`);
  if (error instanceof ApiError && error.status === 501) return t('secretStore.codes.feature_disabled');
  return problemDescription(t, classifyError(error), error);
}

function Fact({ label, children, testId }: { label: string; children: ReactNode; testId: string }) {
  return (
    <div className="min-w-0 space-y-1" data-testid={testId}>
      <dt className="text-caption text-muted-foreground uppercase">{label}</dt>
      <dd className="text-body text-foreground">{children}</dd>
    </div>
  );
}

/** Où vivent les valeurs aujourd'hui : fournisseur, écritures, comptes, identifiants posés (noms seuls). */
function StoreSummary({ store }: { store: SecretStore }) {
  const { t } = useTranslation();
  const external = store.provider !== 'database';
  return (
    <section className="space-y-4 rounded-xl border bg-surface-1 p-4" data-testid="secret-store-summary">
      <h2 className="flex items-center gap-2 text-caption text-muted-foreground uppercase">
        {external ? (
          <VaultIcon className="size-3.5" aria-hidden />
        ) : (
          <DatabaseIcon className="size-3.5" aria-hidden />
        )}
        {t('secretStore.summary.title')}
      </h2>
      <dl className="grid grid-cols-2 gap-4 md:grid-cols-4">
        <Fact label={t('secretStore.summary.provider')} testId="secret-store-provider">
          <span data-provider={store.provider}>{t(`secretStore.providers.${store.provider}`)}</span>
        </Fact>
        <Fact label={t('secretStore.summary.writes')} testId="secret-store-writes">
          {t(`secretStore.writes.${store.writes}`)}
        </Fact>
        <Fact label={t('secretStore.summary.inDatabase')} testId="secret-store-count-database">
          <span className="font-mono">{store.values.database}</span>
        </Fact>
        <Fact label={t('secretStore.summary.inExternal')} testId="secret-store-count-external">
          <span className="font-mono">{store.values.external}</span>
        </Fact>
      </dl>
      {external && (
        <dl className="grid grid-cols-1 gap-4 md:grid-cols-2">
          <Fact label={t('secretStore.summary.parameters')} testId="secret-store-parameters">
            <ul className="space-y-0.5">
              {displayedParameters(store).map(([key, value]) => (
                <li key={key} className="truncate font-mono text-table">
                  <span className="text-muted-foreground">{key}</span> {value}
                </li>
              ))}
            </ul>
          </Fact>
          <Fact label={t('secretStore.summary.credentials')} testId="secret-store-credentials">
            {(store.credentials_set ?? []).length === 0 ? (
              <span className="text-muted-foreground">{t('secretStore.summary.noCredentials')}</span>
            ) : (
              <ul className="space-y-0.5">
                {(store.credentials_set ?? []).map((name) => (
                  <li key={name} className="font-mono text-table">
                    {name}{' '}
                    <span className="text-muted-foreground">{t('secretStore.summary.credentialSet')}</span>
                  </li>
                ))}
              </ul>
            )}
          </Fact>
        </dl>
      )}
      <p className="text-2xs text-muted-foreground">{t('secretStore.summary.readsByForm')}</p>
    </section>
  );
}

function CheckResult({ check }: { check: SecretStoreCheck }) {
  const { t } = useTranslation();
  return (
    <p
      role="status"
      data-testid="secret-store-check-result"
      data-ok={check.ok ? 'true' : 'false'}
      className={
        check.ok
          ? 'flex items-start gap-2 text-control text-success-text'
          : 'flex items-start gap-2 text-control text-danger-text'
      }
    >
      {check.ok ? (
        <CircleCheckIcon className="mt-0.5 size-4 shrink-0" aria-hidden />
      ) : (
        <CircleXIcon className="mt-0.5 size-4 shrink-0" aria-hidden />
      )}
      <span>
        {check.ok
          ? t('secretStore.check.ok', { duration: check.duration_ms ?? 0 })
          : isSecretStoreCode(check.code)
            ? t(`secretStore.codes.${check.code}`)
            : t('secretStore.check.failed')}
        {!check.ok && check.code && <span className="ml-2 font-mono text-2xs opacity-80">{check.code}</span>}
      </span>
    </p>
  );
}

function MigrationResult({ tenantId, result }: { tenantId: string; result: SecretStoreMigration }) {
  const { t } = useTranslation();
  return (
    <section
      className="space-y-2 rounded-xl border bg-surface-1 p-4"
      data-testid="secret-store-migration-result"
    >
      <h3 className="text-caption text-muted-foreground uppercase">
        {t(`secretStore.migration.title.${result.to}`)}
      </h3>
      <p className="text-body text-foreground">
        {t('secretStore.migration.counts', {
          moved: result.moved,
          skipped: result.skipped,
          failed: result.failed,
        })}
      </p>
      {(result.failures ?? []).length > 0 && (
        <ul className="space-y-0.5" data-testid="secret-store-migration-failures">
          {(result.failures ?? []).map((failure) => (
            <li key={failure.secret_id} className="font-mono text-table text-danger-text">
              <EntityRef
                tenantId={tenantId}
                kind="secret"
                id={failure.secret_id}
                className="text-danger-text"
              />{' '}
              — {failure.code}
            </li>
          ))}
        </ul>
      )}
    </section>
  );
}

/**
 * « Coffre des secrets » du locataire (ADR 0095) : où vivent les valeurs des secrets (`/secrets`), et la
 * désignation d'un coffre externe choisi par le client — Azure Key Vault, HashiCorp Vault (KV v2), AWS Secrets
 * Manager. Tout exige `/tenant/admin` (lectures comprises : 403 → « accès refusé »). Les identifiants se saisissent
 * et ne se relisent jamais ; le formulaire vit dans `EphemeralMutations` (aucune valeur saisie dans un cache).
 */
export function SecretStorePage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const store = useQuery(secretStoreQuery(tenantId));
  const [check, setCheck] = useState<SecretStoreCheck | undefined>(undefined);
  const [migration, setMigration] = useState<SecretStoreMigration | undefined>(undefined);
  const [confirmRemove, setConfirmRemove] = useState(false);
  // Le fournisseur du DERNIER envoi : c'est lui que nomme un 400 `SECRET_STORE_INVALID`.
  const submitted = useRef<string | undefined>(undefined);
  const resource = { type: 'tenant', id: tenantId } as const;

  const refresh = (next?: SecretStore) => {
    if (next) queryClient.setQueryData(secretStoreKeys.store(tenantId), next);
    return queryClient.invalidateQueries({ queryKey: secretStoreKeys.store(tenantId) });
  };

  const checkMutation = useMutation({
    mutationFn: checkSecretStore,
    gcTime: 0,
    onSuccess: setCheck,
    onError: (error) => toast.error(secretStoreFailure(t, error)),
  });
  const migrateMutation = useMutation({
    mutationFn: (to: MigrationTarget) => migrateSecretStore(to),
    gcTime: 0,
    onSuccess: async (result) => {
      setMigration(result);
      toast.success(t(`secretStore.migration.done.${result.to}`));
      await refresh();
    },
    onError: (error) => toast.error(secretStoreFailure(t, error)),
  });
  const removeMutation = useMutation({
    mutationFn: deleteSecretStore,
    gcTime: 0,
    onSuccess: async () => {
      setConfirmRemove(false);
      setCheck(undefined);
      toast.success(t('secretStore.remove.done'));
      await refresh();
    },
    onError: (error) => {
      setConfirmRemove(false);
      toast.error(secretStoreFailure(t, error));
    },
  });

  if (store.isPending) {
    return (
      <Frame>
        <ResourceState kind="loading" rows={4} />
      </Frame>
    );
  }
  if (store.error) {
    return (
      <Frame>
        <ResourceState
          kind={classifyError(store.error)}
          detail={errorDetail(store.error)}
          error={store.error}
        />
      </Frame>
    );
  }
  const current = store.data;
  const external = current.provider !== 'database';
  const providers = offeredProviders(current);

  return (
    <Frame>
      <StoreSummary store={current} />

      <section className="space-y-3" data-testid="secret-store-actions">
        <div className="flex flex-wrap items-center gap-2">
          <Can {...ADMIN} resource={resource} mode="disable">
            <Button
              variant="outline"
              onClick={() => checkMutation.mutate()}
              disabled={checkMutation.isPending}
              data-testid="secret-store-check"
            >
              {checkMutation.isPending ? <Spinner /> : <ShieldCheckIcon aria-hidden />}
              {t('secretStore.check.action')}
            </Button>
          </Can>
          {external && current.values.database > 0 && (
            <Can {...ADMIN} resource={resource} mode="disable">
              <Button
                variant="outline"
                onClick={() => migrateMutation.mutate('external')}
                disabled={migrateMutation.isPending}
                data-testid="secret-store-migrate-external"
              >
                {migrateMutation.isPending && migrateMutation.variables === 'external' && <Spinner />}
                {t('secretStore.migration.toExternal', { count: current.values.database })}
              </Button>
            </Can>
          )}
          {current.values.external > 0 && (
            <Can {...ADMIN} resource={resource} mode="disable">
              <Button
                variant="outline"
                onClick={() => migrateMutation.mutate('database')}
                disabled={migrateMutation.isPending}
                data-testid="secret-store-migrate-database"
              >
                {migrateMutation.isPending && migrateMutation.variables === 'database' && <Spinner />}
                {t('secretStore.migration.toDatabase', { count: current.values.external })}
              </Button>
            </Can>
          )}
          {external && (
            <Can {...ADMIN} resource={resource} mode="disable">
              <Button
                variant="destructive"
                onClick={() => setConfirmRemove(true)}
                data-testid="secret-store-remove"
              >
                {t('secretStore.remove.action')}
              </Button>
            </Can>
          )}
        </div>
        {check && <CheckResult check={check} />}
        {external && current.values.external > 0 && (
          <p className="text-2xs text-muted-foreground" data-testid="secret-store-in-use">
            {t('secretStore.remove.inUse', { count: current.values.external })}
          </p>
        )}
      </section>

      {migration && <MigrationResult tenantId={tenantId} result={migration} />}

      <section className="space-y-3">
        <h2 className="text-caption text-muted-foreground uppercase">
          {external ? t('secretStore.form.editTitle') : t('secretStore.form.createTitle')}
        </h2>
        <p className="text-2xs text-muted-foreground">{t('secretStore.form.help')}</p>
        {providers.length === 0 ? (
          <ResourceState kind="unavailable" detail={t('secretStore.form.noProvider')} />
        ) : (
          <EphemeralMutations>
            <ResourceForm
              // Une nouvelle version du coffre (après enregistrement) repart de ses valeurs, identifiants vides.
              key={current.updated ?? current.provider}
              mode="create"
              schema={secretStoreSchema(current)}
              fields={secretStoreFields(t, current)}
              initialValues={secretStoreValues(current)}
              toPayload={toSecretStoreInput}
              onCreate={async (payload) => {
                const input = payload as SecretStoreInput;
                submitted.current = input.provider;
                const saved = await updateSecretStore(input);
                setCheck(undefined);
                toast.success(t('secretStore.form.saved'));
                await refresh(saved);
              }}
              mapServerError={(error) => secretStoreServerError(t, submitted.current)(error)}
              submitLabel={t('secretStore.form.submit')}
              permission={{ ...ADMIN, resource }}
              testId="secret-store-form"
            />
          </EphemeralMutations>
        )}
      </section>

      <ConfirmDialog
        open={confirmRemove}
        onOpenChange={setConfirmRemove}
        title={t('secretStore.remove.title')}
        description={t('secretStore.remove.confirm')}
        confirmLabel={t('secretStore.remove.action')}
        pending={removeMutation.isPending}
        onConfirm={() => removeMutation.mutate()}
        testId="secret-store-remove-dialog"
      />
    </Frame>
  );
}

function Frame({ children }: { children: ReactNode }) {
  const { t } = useTranslation();
  return (
    <div className="mx-auto max-w-4xl space-y-6 px-6 py-5" data-testid="secret-store-page">
      <PageHeader title={t('secretStore.title')} description={t('secretStore.subtitle')} />
      {children}
    </div>
  );
}
