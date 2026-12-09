// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { useMutation } from '@tanstack/react-query';
import { CheckIcon, ShieldCheckIcon, ShieldAlertIcon, XIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { usePlatformAdmin } from '@/auth/use-platform-admin';
import {
  asPage,
  Can,
  classifyError,
  problemDescription,
  ResourceListPage,
  ResourceState,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Spinner } from '@/components/ui/spinner';
import { DefinitionList, DefinitionRow } from '@/features/data/definition';
import {
  checkInfrastructure,
  type ContractInfrastructureCheck,
  type ContractRightCheck,
} from './infrastructure-api';
import { infrastructureErrorCode, infrastructureErrorMessage, rightLabel } from './infrastructure-forms';

/**
 * « Vérifier les droits » d'une infrastructure Kubernetes : `POST /infrastructures/{id}/check`, une
 * `SelfSubjectAccessReview` par droit dont graal a besoin dans le namespace effectif, plus un GET du
 * ServiceAccount des runs. Un refus est un RÉSULTAT (`ready: false`), pas une erreur ; les erreurs
 * nommées (apiserver injoignable, cible sans Kubernetes, infrastructure partagée) s'affichent
 * traduites, sans jamais citer le kubeconfig — le serveur ne le rend pas.
 *
 * Gardé par `/infrastructure/edit` (le serveur exige le droit de modifier l'infrastructure).
 */
export function InfrastructureCheckPanel({
  infrastructureId,
  mode,
}: {
  infrastructureId: string;
  /** Mode de la cible : hors `kubeconfig`, seule la plateforme vérifie (identité de graal-api, 403 sinon). */
  mode: string;
}) {
  const { t } = useTranslation();
  const { isPlatformAdmin } = usePlatformAdmin();
  const platformOnly = !isPlatformAdmin && mode !== 'kubeconfig';
  const [result, setResult] = useState<ContractInfrastructureCheck | undefined>();
  const check = useMutation({
    mutationFn: () => checkInfrastructure(infrastructureId),
    onMutate: () => setResult(undefined),
    onSuccess: setResult,
  });
  const failure = check.error;
  const failureKind = failure ? classifyError(failure) : null;
  const failureText =
    failure instanceof ApiError
      ? infrastructureErrorCode(failure) === 'KUBECONFIG_PLATFORM_ADMIN_ONLY'
        ? t('admin.infrastructures.check.platformOnly')
        : (infrastructureErrorMessage(t, failure) ?? problemDescription(t, classifyError(failure), failure))
      : failure
        ? problemDescription(t, 'error', failure)
        : undefined;

  const columns: ListColumn<ContractRightCheck>[] = [
    {
      id: 'resource',
      header: t('admin.infrastructures.check.columns.resource'),
      cell: (row) => <span className="font-mono text-xs text-foreground">{rightLabel(row)}</span>,
    },
    {
      id: 'verb',
      header: t('admin.infrastructures.check.columns.verb'),
      cell: (row) => <span className="font-mono text-xs">{row.verb ?? '—'}</span>,
    },
    {
      id: 'required',
      header: t('admin.infrastructures.check.columns.required'),
      cell: (row) =>
        row.required ? (
          <span className="text-foreground">{t('admin.infrastructures.check.required')}</span>
        ) : (
          <span className="text-muted-foreground">{t('admin.infrastructures.check.optional')}</span>
        ),
    },
    {
      id: 'allowed',
      header: t('admin.infrastructures.check.columns.allowed'),
      cell: (row) =>
        row.allowed ? (
          <span className="inline-flex items-center gap-1 text-success-text" data-allowed="true">
            <CheckIcon className="size-3.5" aria-hidden />
            {t('admin.infrastructures.check.allowed')}
          </span>
        ) : (
          <span
            className={
              row.required
                ? 'inline-flex items-center gap-1 text-danger-text'
                : 'inline-flex items-center gap-1 text-muted-foreground'
            }
            data-allowed="false"
          >
            <XIcon className="size-3.5" aria-hidden />
            {t('admin.infrastructures.check.denied')}
          </span>
        ),
    },
    {
      id: 'reason',
      header: t('admin.infrastructures.check.columns.reason'),
      cell: (row) => <span className="text-muted-foreground">{row.reason ?? '—'}</span>,
    },
  ];

  return (
    <div className="space-y-4" data-testid="infrastructure-check">
      <div className="flex max-w-3xl flex-wrap items-center justify-between gap-3">
        <p className="text-control text-muted-foreground">{t('admin.infrastructures.check.hint')}</p>
        <Can
          permission="/infrastructure/edit"
          resource={{ type: 'infrastructure', id: infrastructureId }}
          mode="disable"
        >
          <Button
            onClick={() => check.mutate()}
            disabled={check.isPending || platformOnly}
            data-testid="infrastructure-check-run"
          >
            {check.isPending ? <Spinner /> : <ShieldCheckIcon aria-hidden />}
            {check.isPending
              ? t('admin.infrastructures.check.running')
              : t('admin.infrastructures.check.run')}
          </Button>
        </Can>
      </div>

      {platformOnly && (
        <p
          className="max-w-3xl text-control text-muted-foreground"
          data-testid="infrastructure-check-platform-only"
        >
          {t('admin.infrastructures.check.platformOnly')}
        </p>
      )}

      {failureKind && failureText && (
        <div
          role="alert"
          data-testid="infrastructure-check-error"
          data-kind={failureKind}
          className="max-w-3xl rounded-lg border border-danger/30 bg-danger-subtle px-3 py-2 text-control text-danger-text"
        >
          <p className="font-medium">{t('admin.infrastructures.check.failed')}</p>
          <p className="text-2xs opacity-90">{failureText}</p>
        </div>
      )}

      {result ? (
        <>
          <DefinitionList testId="infrastructure-check-result">
            <DefinitionRow label={t('admin.infrastructures.check.status')}>
              {result.ready ? (
                <Badge variant="success" data-status="ready">
                  <ShieldCheckIcon aria-hidden />
                  {t('admin.infrastructures.check.ready')}
                </Badge>
              ) : (
                <Badge variant="destructive" data-status="insufficient">
                  <ShieldAlertIcon aria-hidden />
                  {t('admin.infrastructures.check.insufficient')}
                </Badge>
              )}
            </DefinitionRow>
            <DefinitionRow label={t('admin.infrastructures.check.server')}>
              <span className="font-mono text-xs">{result.server ?? '—'}</span>
            </DefinitionRow>
            <DefinitionRow label={t('admin.infrastructures.check.namespace')}>
              <span className="font-mono text-xs">{result.namespace ?? '—'}</span>
            </DefinitionRow>
          </DefinitionList>
          <ResourceListPage<ContractRightCheck>
            title={t('admin.infrastructures.check.rightsTitle')}
            description={t('admin.infrastructures.check.rightsHint')}
            state={{ isPending: false, error: null, data: asPage(result.checks ?? []) }}
            columns={columns}
            rowKey={(row) => `${row.verb ?? ''} ${rightLabel(row)}`}
            pagination={{ mode: 'client', size: 50 }}
            empty={{ title: t('admin.infrastructures.check.noRights') }}
            testId="infrastructure-check-rights"
          />
        </>
      ) : (
        !failureKind && <ResourceState kind="empty" title={t('admin.infrastructures.check.idle')} />
      )}
    </div>
  );
}
