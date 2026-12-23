// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { infrastructuresQuery, instanceTypesQuery } from '@/api/queries';
import { classifyError, errorCode, errorDetail, ResourceForm, type FieldSpec } from '@/components/patterns';
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { z } from 'zod';
import {
  decideInfrastructure,
  infrastructureChoiceSchema,
  usableInfrastructures,
  type UsableInfrastructure,
} from './infrastructure-choice';

/** `instanceType`: the instance type chosen AT LAUNCH (F4.2, lot L05); absent, the job's. */
type Launch<T> = (infrastructureId: string, instanceType?: string) => Promise<T>;

/** Selector value meaning "the job's instance type" (nothing is sent). */
export const JOB_INSTANCE_TYPE = '__job__';

/**
 * Launch of a run (job, workflow, rerun) with the tenant's infrastructure.
 *
 * The "Run" button sent `{}` and received a 400 `infrastructure_id` (27/09 review,
 * `contract.ts` l.167-168). The infrastructure is now read on click (`GET /infrastructures`):
 * alone, it is implicit; several, a `ResourceForm` dialog asks which one; none,
 * we say so instead of sending a request lost in advance. See `infrastructure-choice.ts`.
 *
 * `start(launch)` receives the function that creates the run for a given infrastructure: the same
 * hook serves the job, the workflow and "Rerun".
 */
const PAYMENT_REFUSALS = ['NO_VALID_PAYMENT_METHOD', 'PAYMENT_VALID_METHOD_NOT_FOUND'];

export function useRunLauncher<T>({
  tenantId,
  onLaunched,
  failureMessage,
}: {
  tenantId: string;
  onLaunched: (created: T) => void | Promise<void>;
  /** Toast message when the implicit launch fails (already translated). */
  failureMessage: string;
}): {
  start: (launch: Launch<T>, preferred?: string, options?: { askInstanceType?: boolean }) => Promise<void>;
  dialog: ReactNode;
  pending: boolean;
} {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [resolving, setResolving] = useState(false);
  const [choice, setChoice] = useState<{
    options: UsableInfrastructure[];
    launch: Launch<T>;
    /** Instance types offered (F4.2); absent: the dialog asks only for the infrastructure. */
    instanceTypes?: string[];
  } | null>(null);

  // Payment method guard (SaaS, `GRAAL_PAYMENT_METHOD_GATE`), said in plain words. Two codes:
  // `NO_VALID_PAYMENT_METHOD` (no row) and `PAYMENT_VALID_METHOD_NOT_FOUND` (rows, none `succeeded`:
  // PaymentMethodManager throws).
  const launchFailed = (error: unknown) =>
    PAYMENT_REFUSALS.includes(errorCode(error) ?? '')
      ? toast.error(t('run.launch.noPaymentMethod'), { description: t('run.launch.noPaymentMethodHelp') })
      : toast.error(failureMessage, { description: errorDetail(error) });
  const mutation = useMutation({
    mutationFn: ({
      launch,
      infrastructureId,
      instanceType,
    }: {
      launch: Launch<T>;
      infrastructureId: string;
      instanceType?: string;
    }) => launch(infrastructureId, instanceType),
    onSuccess: async (created) => {
      setChoice(null);
      await onLaunched(created);
    },
  });

  /** `preferred`: infrastructure already known ("Rerun" reuses the run's) — no read. */
  const start = async (launch: Launch<T>, preferred?: string, options?: { askInstanceType?: boolean }) => {
    if (options?.askInstanceType) {
      // F4.2: the dialog always opens, with the infrastructure AND the instance type of the run.
      setResolving(true);
      try {
        const [infrastructures, instanceTypes] = await Promise.all([
          queryClient.fetchQuery(infrastructuresQuery(tenantId)),
          queryClient.fetchQuery(instanceTypesQuery(tenantId)),
        ]);
        const usable = usableInfrastructures(infrastructures);
        if (usable.length === 0) {
          toast.error(t('run.launch.none'), { description: t('run.launch.noneHelp') });
        } else {
          setChoice({
            options: usable,
            launch,
            instanceTypes: instanceTypes.flatMap((type) =>
              typeof type.id === 'string' && type.id ? [type.id] : [],
            ),
          });
        }
      } catch (error) {
        toast.error(
          classifyError(error) === 'unavailable'
            ? t('patterns.states.unavailable.title')
            : t('run.launch.loadFailed'),
          { description: errorDetail(error) },
        );
      } finally {
        setResolving(false);
      }
      return;
    }
    if (preferred) {
      mutation.mutate({ launch, infrastructureId: preferred }, { onError: launchFailed });
      return;
    }
    setResolving(true);
    try {
      const decision = decideInfrastructure(await queryClient.fetchQuery(infrastructuresQuery(tenantId)));
      if (decision.kind === 'none') {
        toast.error(t('run.launch.none'), { description: t('run.launch.noneHelp') });
      } else if (decision.kind === 'implicit') {
        mutation.mutate({ launch, infrastructureId: decision.infrastructureId }, { onError: launchFailed });
      } else {
        setChoice({ options: decision.options, launch });
      }
    } catch (error) {
      // 501 included: a disabled read is not "an error", but the run will not start.
      toast.error(
        classifyError(error) === 'unavailable'
          ? t('patterns.states.unavailable.title')
          : t('run.launch.loadFailed'),
        { description: errorDetail(error) },
      );
    } finally {
      setResolving(false);
    }
  };

  const fields: FieldSpec[] = choice
    ? [
        {
          name: 'infrastructureId',
          kind: 'select',
          label: t('run.launch.field'),
          required: true,
          wide: true,
          options: choice.options.map((option) => ({
            value: option.id,
            label: option.detail ? `${option.name} · ${option.detail}` : option.name,
          })),
        },
        ...(choice.instanceTypes
          ? [
              {
                name: 'instanceType',
                kind: 'select' as const,
                label: t('run.launch.instanceType'),
                description: t('run.launch.instanceTypeHelp'),
                wide: true,
                options: [
                  { value: JOB_INSTANCE_TYPE, label: t('run.launch.jobInstanceType') },
                  ...choice.instanceTypes.map((id) => ({ value: id, label: id })),
                ],
              },
            ]
          : []),
      ]
    : [];

  const dialog = (
    <Dialog open={choice !== null} onOpenChange={(open) => (open ? undefined : setChoice(null))}>
      <DialogContent data-testid="run-launch-dialog">
        <DialogHeader>
          <DialogTitle>{t('run.launch.title')}</DialogTitle>
          <DialogDescription>{t('run.launch.description')}</DialogDescription>
        </DialogHeader>
        {choice && (
          <ResourceForm
            mode="create"
            schema={
              choice.instanceTypes
                ? infrastructureChoiceSchema(choice.options).extend({ instanceType: z.string().optional() })
                : infrastructureChoiceSchema(choice.options)
            }
            fields={fields}
            initialValues={{
              infrastructureId: choice.options[0]?.id ?? '',
              ...(choice.instanceTypes ? { instanceType: JOB_INSTANCE_TYPE } : {}),
            }}
            submitLabel={t('run.launch.submit')}
            onCancel={() => setChoice(null)}
            onCreate={(payload) => {
              const values = payload as { infrastructureId?: unknown; instanceType?: unknown };
              const instanceType =
                typeof values.instanceType === 'string' && values.instanceType !== JOB_INSTANCE_TYPE
                  ? values.instanceType
                  : undefined;
              return mutation.mutateAsync({
                launch: choice.launch,
                infrastructureId: String(values.infrastructureId ?? ''),
                ...(instanceType ? { instanceType } : {}),
              });
            }}
            testId="run-launch-form"
          />
        )}
      </DialogContent>
    </Dialog>
  );

  return { start, dialog, pending: resolving || mutation.isPending };
}
