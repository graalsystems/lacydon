// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { PageHeader, ResourceForm } from '@/components/patterns';
import { accessHref, accessKeys, createSecret } from '../access-api';
import { EphemeralMutations } from '../ephemeral-mutations';
import { secretCreateSchema, secretFields, toSecretCreatePayload } from '../access-forms';

/**
 * New secret (porting README #46). The value is typed in a masked field and goes once
 * in `data`: the backend seals it before writing (`SecretManager#createSecret`, AES-GCM, ADR 0015).
 * The response carries the clear text; `createSecret` removes it before it reaches the screen.
 */
export function SecretCreatePage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const create = useMutation({
    mutationFn: (payload: ReturnType<typeof toSecretCreatePayload>) => createSecret(payload),
    // The typed value is in `variables`: we do not keep this mutation after use. The
    // INTERNAL one of `ResourceForm` (frozen pattern) lives in the separate cache of `EphemeralMutations`.
    gcTime: 0,
    onSuccess: async (secret) => {
      toast.success(t('access.secrets.created', { name: secret.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: accessKeys.secrets(tenantId) });
      await navigate({
        to: secret.id ? accessHref.secret(tenantId, secret.id) : accessHref.secrets(tenantId),
      });
    },
  });

  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('access.secrets.newTitle')} description={t('access.secrets.newSubtitle')} />
      <EphemeralMutations>
        <ResourceForm
          mode="create"
          schema={secretCreateSchema}
          fields={secretFields(t, 'create')}
          initialValues={{ name: '', description: '', value: '' }}
          toPayload={toSecretCreatePayload}
          onCreate={(payload) => create.mutateAsync(payload as ReturnType<typeof toSecretCreatePayload>)}
          onCancel={() => void navigate({ to: accessHref.secrets(tenantId) })}
          permission={{ permission: '/secret/create', resource: { type: 'tenant', id: tenantId } }}
          testId="secret-form"
        />
      </EphemeralMutations>
    </div>
  );
}
