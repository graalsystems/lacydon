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
 * Nouveau secret (porting README #46). La valeur est saisie dans un champ masqué et part une fois
 * dans `data` : le backend la scelle avant d'écrire (`SecretManager#createSecret`, AES-GCM, ADR 0015).
 * La réponse porte le clair ; `createSecret` le retire avant qu'il ne touche l'écran.
 */
export function SecretCreatePage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const create = useMutation({
    mutationFn: (payload: ReturnType<typeof toSecretCreatePayload>) => createSecret(payload),
    // La valeur saisie est dans `variables` : on ne garde pas cette mutation après usage. Celle,
    // INTERNE, de `ResourceForm` (pattern gelé) vit dans le cache à part d'`EphemeralMutations`.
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
