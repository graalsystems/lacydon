// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { ShieldCheckIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { classifyError, errorDetail, PageHeader, ResourceForm, ResourceState } from '@/components/patterns';
import type { FieldSpec } from '@/components/patterns';
import {
  MFA_METHODS,
  MFA_POLICIES,
  mfaKeys,
  mfaPolicyQuery,
  mfaSchema,
  putMfaPolicy,
  toMfaPayload,
  type ContractMfaPolicy,
} from './mfa-api';

/**
 * "Two-factor authentication" of the tenant (F8.8): the policy in force in its realm (read back), then the
 * form that changes it (`PUT /mfa-policy`). Reserved to `/tenant/admin`: without this permission, the read
 * itself is refused (403) and the page says so.
 */
export function MfaPage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const policy = useQuery(mfaPolicyQuery(tenantId));
  const save = useMutation({
    mutationFn: putMfaPolicy,
    onSuccess: (updated) => {
      toast.success(t('mfa.saved'));
      queryClient.setQueryData(mfaKeys.policy(tenantId), updated);
    },
  });
  const fields: FieldSpec[] = [
    {
      name: 'policy',
      label: t('mfa.fields.policy'),
      description: t('mfa.fields.policyHelp'),
      kind: 'select',
      options: MFA_POLICIES.map((value) => ({ value, label: t(`mfa.policies.${value}`) })),
    },
    {
      name: 'method',
      label: t('mfa.fields.method'),
      description: t('mfa.fields.methodHelp'),
      kind: 'select',
      options: MFA_METHODS.map((value) => ({ value, label: t(`mfa.methods.${value}`) })),
    },
  ];
  const current: ContractMfaPolicy | undefined = policy.data;

  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5" data-testid="mfa-page">
      <PageHeader title={t('mfa.title')} description={t('mfa.subtitle', { tenant: tenantId })} />
      {policy.isPending ? (
        <ResourceState kind="loading" rows={3} />
      ) : policy.error ? (
        <ResourceState
          kind={classifyError(policy.error)}
          detail={errorDetail(policy.error)}
          error={policy.error}
        />
      ) : (
        <>
          <section
            className="flex items-start gap-3 rounded-xl border bg-surface-1 p-4"
            data-testid="mfa-current"
          >
            <ShieldCheckIcon className="mt-0.5 size-4 shrink-0 text-signal-text" aria-hidden />
            <div className="space-y-1">
              <p className="text-body font-medium text-foreground" data-testid="mfa-current-policy">
                {t(`mfa.current.${current?.policy ?? 'OFF'}`, {
                  method: t(`mfa.methods.${current?.method ?? 'OTP'}`),
                })}
              </p>
              {current?.policy === 'ADMINS' && typeof current.administrators === 'number' && (
                <p className="text-table text-muted-foreground" data-testid="mfa-administrators">
                  {t('mfa.administrators', { count: current.administrators })}
                </p>
              )}
              <p className="text-table text-muted-foreground">{t('mfa.enrolment')}</p>
            </div>
          </section>
          <ResourceForm
            key={`${current?.policy ?? 'OFF'}-${current?.method ?? 'OTP'}`}
            mode="create"
            schema={mfaSchema}
            fields={fields}
            initialValues={{ policy: current?.policy ?? 'OFF', method: current?.method ?? 'OTP' }}
            toPayload={(values) => toMfaPayload(values)}
            onCreate={(payload) => save.mutateAsync(payload as ContractMfaPolicy)}
            submitLabel={t('mfa.save')}
            permission={{ permission: '/tenant/admin', resource: { type: 'tenant', id: tenantId } }}
            testId="mfa-form"
          />
        </>
      )}
    </div>
  );
}
