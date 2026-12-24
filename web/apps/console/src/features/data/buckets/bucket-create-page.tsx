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
 * Declare a bucket (porting README #68, legacy `data/bucket/new`). `POST /buckets`: the keys are sent
 * once and go into the tenant's vault (`BucketManager#createBucket`, ADR 0015). It is no longer
 * a 501: the legacy `tenant-secret-store` (Vault) has been replaced by the vault encrypted in the database
 * since 2026-09-26 (backend debt 26).
 *
 * The keys stay in no cache: `EphemeralMutations` for the internal mutation of
 * `ResourceForm`, and `createBucket` called directly.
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
