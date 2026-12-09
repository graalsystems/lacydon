// SPDX-License-Identifier: Apache-2.0
import { useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { PageHeader, ResourceForm } from '@/components/patterns';
import { EphemeralMutations } from '@/features/access/ephemeral-mutations';
import { bucketKeys, createBucket, type BucketInput } from './bucket-api';
import {
  bucketCreateGuard,
  bucketDefaults,
  bucketFields,
  bucketSchema,
  toBucketPayload,
} from './bucket-forms';

/**
 * Déclarer un bucket (porting README #68, legacy `data/bucket/new`). `POST /buckets` : les clés partent
 * une fois et rejoignent le coffre du locataire (`BucketManager#createBucket`, ADR 0015). Ce n'est plus
 * un 501 : le `tenant-secret-store` du legacy (Vault) est remplacé par le coffre chiffré en base depuis
 * le 2026-09-26 (dette 26 du backend).
 *
 * Les clés ne restent dans aucun cache : `EphemeralMutations` pour la mutation interne de
 * `ResourceForm`, et `createBucket` appelé directement.
 */
export function BucketCreatePage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();

  const create = async (payload: unknown) => {
    const bucket = await createBucket(payload as BucketInput);
    toast.success(t('bucketManage.created', { name: bucket.name ?? '' }));
    await queryClient.invalidateQueries({ queryKey: bucketKeys.all(tenantId) });
    await navigate({
      to: bucket.id ? `/${tenantId}/buckets/${encodeURIComponent(bucket.id)}` : `/${tenantId}/buckets`,
    });
  };

  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('bucketManage.newTitle')} description={t('bucketManage.newSubtitle')} />
      <EphemeralMutations>
        <ResourceForm
          mode="create"
          schema={bucketSchema(t)}
          fields={bucketFields(t)}
          initialValues={bucketDefaults()}
          toPayload={toBucketPayload}
          onCreate={create}
          onCancel={() => void navigate({ to: `/${tenantId}/buckets` })}
          permission={bucketCreateGuard(tenantId)}
          testId="bucket-form"
        />
      </EphemeralMutations>
    </div>
  );
}
