// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { createWorkflowRun, type ContractWorkflow, type ContractWorkflowRun } from '@/api/contract';
import { infrastructuresQuery } from '@/api/queries';
import {
  classifyError,
  ResourceForm,
  ResourceState,
  type FieldSpec,
  type FormValues,
} from '@/components/patterns';
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { usableInfrastructures } from '@/features/runs/infrastructure-choice';
import { inputFields, inputInitialValues, inputsSchema, toRunParameters } from './workflow-inputs';

/**
 * « Lancer » un workflow qui déclare des paramètres (ADR 0102 §4) : l'infrastructure du run et un
 * formulaire généré depuis `inputs` (type, valeurs permises, défaut, obligatoire). Les valeurs partent en
 * `parameters` ; le serveur revérifie (400 `WORKFLOW_INVALID`, affiché dans le bandeau du formulaire).
 */
export function WorkflowLaunchDialog({
  tenantId,
  workflow,
  open,
  onOpenChange,
  onLaunched,
}: {
  tenantId: string;
  workflow: ContractWorkflow;
  open: boolean;
  onOpenChange: (open: boolean) => void;
  onLaunched: (run: ContractWorkflowRun) => void | Promise<void>;
}) {
  const { t } = useTranslation();
  const infrastructures = useQuery({ ...infrastructuresQuery(tenantId), enabled: open });
  const usable = usableInfrastructures(infrastructures.data);
  const inputs = workflow.inputs ?? [];

  const fields: FieldSpec[] = [
    {
      name: 'infrastructureId',
      kind: 'select',
      label: t('workflowEditor.launch.infrastructure'),
      required: true,
      wide: true,
      options: usable.map((option) => ({
        value: option.id,
        label: option.detail ? `${option.name} · ${option.detail}` : option.name,
      })),
    },
    ...inputFields(t, inputs),
  ];
  const schema = inputsSchema(t, inputs).superRefine((values, context) => {
    if (!usable.some((option) => option.id === values['infrastructureId']))
      context.addIssue({ code: 'custom', path: ['infrastructureId'], message: 'required' });
  });

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent
        data-testid="workflow-launch-dialog"
        className="max-h-[85vh] overflow-y-auto sm:max-w-xl"
      >
        <DialogHeader>
          <DialogTitle>{t('workflowEditor.launch.title')}</DialogTitle>
          <DialogDescription>{t('workflowEditor.launch.description')}</DialogDescription>
        </DialogHeader>
        {infrastructures.isPending ? (
          <ResourceState kind="loading" rows={2} />
        ) : infrastructures.error ? (
          <ResourceState kind={classifyError(infrastructures.error)} error={infrastructures.error} />
        ) : usable.length === 0 ? (
          <ResourceState kind="empty" description={t('workflowEditor.launch.noInfrastructure')} />
        ) : (
          <ResourceForm
            mode="create"
            schema={schema}
            fields={fields}
            initialValues={
              { infrastructureId: usable[0]?.id ?? '', ...inputInitialValues(inputs) } satisfies FormValues
            }
            submitLabel={t('workflowEditor.launch.submit')}
            onCancel={() => onOpenChange(false)}
            toPayload={(values) => values}
            onCreate={async (payload) => {
              const values = payload as FormValues;
              const parameters = toRunParameters(inputs, values);
              const run = await createWorkflowRun(workflow.id ?? '', {
                infrastructure_id: String(values['infrastructureId'] ?? ''),
                ...(parameters.length > 0 ? { parameters } : {}),
              });
              await onLaunched(run);
              return run;
            }}
            testId="workflow-launch-form"
          />
        )}
      </DialogContent>
    </Dialog>
  );
}
