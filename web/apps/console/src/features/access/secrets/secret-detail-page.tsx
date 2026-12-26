// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { LockKeyholeIcon, ShieldPlusIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { queryKeys } from '@/api/queries';
import { ResourceDetailPage, ResourceForm, type DetailTab } from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { DefinitionList, DefinitionRow, LabelChips } from '@/features/data/definition';
import { formatRelative } from '@/lib/format';
import {
  accessHref,
  accessKeys,
  deleteSecret,
  patchSecret,
  secretQuery,
  type ContractSecret,
} from '../access-api';
import {
  secretEditSchema,
  secretFields,
  secretRotateSchemaFor,
  secretValueFields,
  toSecretEditPayload,
  toSecretRotatePatch,
} from '../access-forms';
import { secretWriting } from '../secret-encoding';
import { bucketQuery } from '@/features/data/buckets/bucket-api';
import { EntityRef } from '@/features/references/entity-ref';
import { otherLabels, secretDestinations, secretProject, useSecretUsage } from './secret-usage';
import { SecretDestinations, SecretUsageList } from './secret-usage-view';
import { EphemeralMutations } from '../ephemeral-mutations';
import { SECRET_TABS, type SecretTab } from '../access-tabs';
import { ResourceAccess } from '../assignment-lists';
import { DeleteAction } from '../delete-action';
import { GrantForm } from '../grant-form';

/**
 * Secret — detail (porting README #47). **The value is never shown again**, and the console does not
 * even request it: `GET /secrets/{id}?data` (`findSecretDataById`) is used nowhere. The
 * legacy had an "Afficher" button (`secret-details.component.ts`, `atob`): it is not ported.
 *
 *   - Summary: name (the key a job reads), description, project and destination (labels), who
 *     uses it (jobs, connections: `secret-usage.ts`, 2026-11-06), tags, dates.
 *   - Definition: name and description (`PATCH`, JSON Patch without `/data`).
 *   - Value: REPLACE it (`replace /data`) — the old one is neither read nor shown.
 *   - Access: who holds a role on this secret (`GET /assignments?resource_type=secret`), grant and
 *     revocation. It is the only scope a secret has today: it has no project (DM-13).
 */
export function SecretDetailPage({
  tenantId,
  secretId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  secretId: string;
  tab: SecretTab;
  onTabChange: (tab: SecretTab) => void;
}) {
  const { t, i18n } = useTranslation();
  const secret = useQuery(secretQuery(tenantId, secretId));
  const name = secret.data?.name ?? secretId;
  const resource = { type: 'secret', id: secretId };

  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('access.secrets.detail.tabs.summary'),
      content: () => <SummaryTab tenantId={tenantId} secret={secret.data} />,
    },
    {
      id: 'definition',
      label: t('access.secrets.detail.tabs.definition'),
      permission: '/secret/edit',
      resource,
      content: () => (secret.data ? <DefinitionTab tenantId={tenantId} secret={secret.data} /> : null),
    },
    {
      id: 'value',
      label: t('access.secrets.detail.tabs.value'),
      permission: '/secret/edit',
      resource,
      content: () => (
        <ValueTab tenantId={tenantId} secretId={secretId} name={name} labels={secret.data?.labels} />
      ),
    },
    {
      id: 'access',
      label: t('access.secrets.detail.tabs.access'),
      content: () => <AccessTab tenantId={tenantId} secretId={secretId} />,
    },
  ];

  return (
    <ResourceDetailPage
      title={<span className="font-mono">{name}</span>}
      description={t('access.secrets.detail.subtitle', {
        when: secret.data?.updated
          ? formatRelative(new Date(secret.data.updated), new Date(), i18n.language)
          : '—',
      })}
      backTo={accessHref.secrets(tenantId)}
      state={{
        isPending: secret.isPending,
        error: secret.error,
        found: !secret.isSuccess || Boolean(secret.data?.id),
      }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(SECRET_TABS.parse(next))}
      actions={
        <DeleteAction
          label={t('access.secrets.detail.delete')}
          confirm={t('access.secrets.detail.confirmDelete', { name })}
          deleted={t('access.secrets.detail.deleted', { name })}
          permission="/secret/delete"
          resource={resource}
          remove={() => deleteSecret(secretId)}
          invalidate={[accessKeys.secrets(tenantId), queryKeys.assignments(tenantId)]}
          backTo={accessHref.secrets(tenantId)}
          testId="secret-delete"
        />
      }
      testId="secret-detail"
    />
  );
}

function SummaryTab({ tenantId, secret }: { tenantId: string; secret: ContractSecret | undefined }) {
  const { t, i18n } = useTranslation();
  const now = new Date();
  // Same read as the list (tenant jobs, connections of the label's project): nothing more per secret.
  const usage = useSecretUsage(tenantId, secret ? [secret] : []);
  if (!secret) return null;
  return (
    <div className="space-y-6">
      <DefinitionList testId="secret-summary">
        <DefinitionRow label={t('access.secrets.fields.name')}>
          <span className="font-mono text-xs">{secret.name ?? '—'}</span>
        </DefinitionRow>
        <DefinitionRow label={t('access.common.identifier')}>
          <span className="font-mono text-xs text-muted-foreground">{secret.id}</span>
        </DefinitionRow>
        <DefinitionRow label={t('access.secrets.detail.value')}>
          <span
            className="inline-flex items-center gap-1.5 text-muted-foreground"
            data-testid="secret-sealed"
          >
            <LockKeyholeIcon className="size-3.5" aria-hidden />
            {t('access.secrets.detail.sealed')}
          </span>
        </DefinitionRow>
        <DefinitionRow label={t('access.common.description')}>
          <span className="text-muted-foreground">{secret.description ?? '—'}</span>
        </DefinitionRow>
        <DefinitionRow label={t('secretUsage.columns.project')}>
          <span data-testid="secret-detail-project">
            <EntityRef
              tenantId={tenantId}
              kind="project"
              id={secretProject(secret)}
              empty={<span className="text-muted-foreground">{t('secretUsage.noProject')}</span>}
            />
          </span>
        </DefinitionRow>
        <DefinitionRow label={t('secretUsage.columns.destination')}>
          <span data-testid="secret-detail-destination">
            <SecretDestinations hosts={secretDestinations(secret)} />
          </span>
        </DefinitionRow>
        <DefinitionRow label={t('secretUsage.columns.usedBy')}>
          <SecretUsageList
            tenantId={tenantId}
            usage={usage.of(secret.id)}
            state={usage}
            testId="secret-detail-used-by"
          />
        </DefinitionRow>
        <DefinitionRow label={t('access.secrets.columns.labels')}>
          <LabelChips labels={otherLabels(secret.labels)} />
        </DefinitionRow>
        <DefinitionRow label={t('access.common.created')}>
          <span className="text-muted-foreground">
            {secret.created ? formatRelative(new Date(secret.created), now, i18n.language) : '—'}
          </span>
        </DefinitionRow>
      </DefinitionList>
      <p className="max-w-2xl text-control text-muted-foreground">{t('access.secrets.detail.usage')}</p>
    </div>
  );
}

function DefinitionTab({ tenantId, secret }: { tenantId: string; secret: ContractSecret }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const save = useMutation({
    mutationFn: (operations: Parameters<typeof patchSecret>[1]) => patchSecret(secret.id ?? '', operations),
    onSuccess: async () => {
      toast.success(t('access.common.saved'));
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: accessKeys.secret(tenantId, secret.id ?? '') }),
        queryClient.invalidateQueries({ queryKey: accessKeys.secrets(tenantId) }),
      ]);
    },
  });
  return (
    <div className="max-w-3xl space-y-3">
      <p className="text-control text-muted-foreground">{t('access.secrets.detail.renameHint')}</p>
      <ResourceForm
        mode="edit"
        original={secret}
        schema={secretEditSchema(secret.name)}
        fields={secretFields(t, 'edit')}
        initialValues={{ name: secret.name ?? '', description: secret.description ?? '' }}
        toPayload={(values) => toSecretEditPayload(secret as Record<string, unknown>, values)}
        onPatch={(operations) => save.mutateAsync(operations)}
        testId="secret-definition"
      />
    </div>
  );
}

/**
 * Replace the value: `ResourceForm` in CREATION mode (the form has no original to
 * compare with, and above all must not have one: it would be the current value). It emits a single
 * `replace /data`. The form is remounted fresh after each replacement: the field empties.
 */
function ValueTab({
  tenantId,
  secretId,
  name,
  labels,
}: {
  tenantId: string;
  secretId: string;
  name: string;
  /** The labels of the secret: they say how its value is written, and whose key it is. */
  labels?: Record<string, string> | undefined;
}) {
  const { t } = useTranslation();
  // `bucket` label: the key of a bucket. MANAGED, its value cannot be replaced (35499723).
  const bucketId = labels?.['bucket'];
  const bucket = useQuery({ ...bucketQuery(tenantId, bucketId ?? ''), enabled: Boolean(bucketId) });
  const managed = bucket.data?.uri?.type === 'managed';
  const queryClient = useQueryClient();
  const [generation, setGeneration] = useState(0);
  const rotate = useMutation({
    mutationFn: (operations: Parameters<typeof patchSecret>[1]) => patchSecret(secretId, operations),
    gcTime: 0,
    onSuccess: async () => {
      toast.success(t('access.secrets.detail.rotated', { name }));
      setGeneration((current) => current + 1);
      await queryClient.invalidateQueries({ queryKey: accessKeys.secret(tenantId, secretId) });
    },
  });
  if (managed) {
    // The backend would refuse with 400 SECRET_MANAGED: we do not offer the gesture, we say why.
    return (
      <div className="max-w-3xl" data-testid="secret-rotate-managed">
        <p className="rounded-lg border bg-surface-2 px-3 py-2 text-control text-muted-foreground">
          {bucket.data?.name
            ? t('access.secrets.detail.managedKey', { bucket: bucket.data.name })
            : t('access.secrets.detail.managedKey', { context: 'unnamed' })}
        </p>
      </div>
    );
  }
  return (
    <div className="max-w-3xl space-y-3">
      <p className="text-control text-muted-foreground">{t('access.secrets.detail.rotateHint')}</p>
      <p className="text-control text-muted-foreground" data-testid="secret-writing">
        {t(`access.secrets.detail.writing.${secretWriting(labels)}`)}
      </p>
      <EphemeralMutations>
        <ResourceForm
          key={generation}
          mode="create"
          schema={secretRotateSchemaFor(secretWriting(labels))}
          fields={secretValueFields(t, 'newValue', secretWriting(labels))}
          initialValues={{ value: '' }}
          toPayload={(values) => toSecretRotatePatch(values, labels)}
          onCreate={(operations) => rotate.mutateAsync(operations as Parameters<typeof patchSecret>[1])}
          submitLabel={t('access.secrets.detail.rotate')}
          testId="secret-rotate"
        />
      </EphemeralMutations>
    </div>
  );
}

function AccessTab({ tenantId, secretId }: { tenantId: string; secretId: string }) {
  const { t } = useTranslation();
  const [granting, setGranting] = useState(false);
  const resource = { type: 'secret', id: secretId };
  return (
    <div className="space-y-6">
      {granting && (
        <section className="space-y-3 rounded-xl border bg-surface-1 p-4" data-testid="secret-grant">
          <h3 className="text-sm font-medium text-foreground">{t('access.grant.title')}</h3>
          <GrantForm
            tenantId={tenantId}
            resource={resource}
            onDone={() => setGranting(false)}
            onCancel={() => setGranting(false)}
          />
        </section>
      )}
      <ResourceAccess
        tenantId={tenantId}
        resource={resource}
        title={t('access.secrets.detail.accessTitle')}
        description={t('access.secrets.detail.accessHint')}
        secondaryActions={
          granting ? undefined : (
            <Button
              variant="outline"
              size="sm"
              onClick={() => setGranting(true)}
              data-testid="secret-grant-open"
            >
              <ShieldPlusIcon />
              {t('access.grant.title')}
            </Button>
          )
        }
        empty={{
          title: t('access.secrets.detail.accessEmpty.title'),
          description: t('access.secrets.detail.accessEmpty.description'),
        }}
        testId="secret-access"
      />
    </div>
  );
}
