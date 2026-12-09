// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { z } from 'zod';
import { createRole, type ContractRole } from '@/api/contract';
import { queryKeys } from '@/api/queries';
import { PageHeader, ResourceForm, type FieldSpec, type FormValues } from '@/components/patterns';

/**
 * Rôle — nouveau. Le legacy avait un champ `content.data` (texte libre « contenu de politique ») ;
 * le schéma `Role` du contrat n'en a pas (`id`, `name`, `type`, `description`, `metadata`) et
 * `POST /roles` ne l'accepte pas : le formulaire s'en tient au contrat. Les permissions d'un rôle
 * ne s'éditent pas ici (aucune opération d'écriture sur `/roles/{id}/permissions` au contrat —
 * signalé dans J3-13).
 */
const schema = z.object({
  name: z.custom<string>((value) => typeof value === 'string' && value.trim().length >= 2, 'required'),
});

export function RoleForm({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();

  const create = useMutation({
    mutationFn: (payload: unknown) => createRole(payload as Parameters<typeof createRole>[0]),
    onSuccess: async (role: ContractRole) => {
      toast.success(t('security.roles.created', { name: role.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: queryKeys.roles(tenantId) });
      await navigate({ to: role.id ? `/${tenantId}/roles/${role.id}` : `/${tenantId}/roles` });
    },
  });

  const fields: FieldSpec[] = [
    {
      name: 'name',
      kind: 'text',
      label: t('security.roles.fields.name'),
      description: t('security.roles.fields.nameHelp'),
      required: true,
      placeholder: 'Data steward',
    },
    { name: 'description', kind: 'textarea', label: t('security.roles.fields.description') },
  ];

  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('security.roles.newTitle')} description={t('security.roles.newSubtitle')} />
      <ResourceForm
        mode="create"
        schema={schema}
        fields={fields}
        initialValues={{ name: '', description: '' } satisfies FormValues}
        toPayload={(values) => {
          const description = typeof values['description'] === 'string' ? values['description'].trim() : '';
          return {
            name: String(values['name'] ?? '').trim(),
            type: 'custom',
            ...(description ? { description } : {}),
          };
        }}
        onCreate={(payload) => create.mutateAsync(payload)}
        onCancel={() => void navigate({ to: `/${tenantId}/roles` })}
        permission={{ permission: '/role/create', resource: { type: 'tenant', id: tenantId } }}
        testId="role-form"
      />
    </div>
  );
}
