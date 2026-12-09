// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { z } from 'zod';
import { createGraph, type ContractGraphDetail } from '@/api/contract';
import { queryKeys } from '@/api/queries';
import {
  labelsField,
  labelsPayload,
  labelsSchema,
  PageHeader,
  ResourceForm,
  type FieldSpec,
  type FormValues,
} from '@/components/patterns';

/**
 * Création d'un graphe — `POST /graphs` (`createGraph`, message `create_graph` du legacy).
 *
 * Le legacy envoyait `description: "temp description"` en dur et une `compatible_framework`
 * entièrement à `false` : on demande une vraie description, et on pose les deux langages que
 * l'export sait produire. `metadata.flow` part vide : le canvas le remplit ensuite.
 */
const schema = z.object({
  name: z.custom<string>(
    (value) => typeof value === 'string' && /^[a-z0-9][a-z0-9-]{1,62}$/u.test(value),
    'invalidName',
  ),
  labels: labelsSchema,
});

export function GraphForm({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const editorHref: string = `/${tenantId}/editor`;

  const create = useMutation({
    mutationFn: (payload: unknown) => createGraph(payload as ContractGraphDetail),
    onSuccess: async (graph: ContractGraphDetail) => {
      toast.success(t('editor.created', { name: graph.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: queryKeys.graphs(tenantId) });
      if (graph.id) await navigate({ to: `/${tenantId}/editor/${graph.id}` });
    },
  });

  const fields: FieldSpec[] = [
    {
      name: 'name',
      kind: 'text',
      label: t('editor.fields.name'),
      description: t('editor.fields.nameHelp'),
      required: true,
      placeholder: 'conso-regionale',
    },
    { name: 'description', kind: 'text', label: t('editor.fields.description'), wide: true },
    labelsField(t),
  ];

  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('editor.newTitle')} description={t('editor.newSubtitle')} />
      <ResourceForm
        mode="create"
        schema={schema}
        fields={fields}
        initialValues={{ name: '', description: '', labels: {} } satisfies FormValues}
        toPayload={(values) => {
          const description = String(values['description'] ?? '').trim();
          const labels = labelsPayload(values['labels']);
          return {
            name: String(values['name'] ?? '').trim(),
            type: 'lowcode',
            version: '0.1',
            ...(description ? { description } : {}),
            ...(labels ? { labels } : {}),
            metadata: {
              flow: { nodes: [], edges: [] },
              compatible_framework: { pyspark: true, pandas: true },
            },
          };
        }}
        onCreate={(payload) => create.mutateAsync(payload)}
        onCancel={() => void navigate({ to: editorHref })}
        testId="graph-form"
      />
    </div>
  );
}
