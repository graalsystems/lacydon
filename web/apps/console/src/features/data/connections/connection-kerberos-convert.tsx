// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import { ArrowRightLeftIcon, KeyRoundIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { z } from 'zod';
import { Can, ResourceForm } from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { k2FormError } from '@/features/admin/kerberos/k2-errors';
import { createRealm, realmKeys, realmsQuery } from '@/features/admin/kerberos/realm-api';
import { DefinitionRow } from '@/features/data/definition';
import {
  createIdentity,
  identitiesQuery,
  identityKeys,
} from '@/features/data/kerberos-identities/identity-api';
import { identityHref } from '@/features/data/kerberos-identities/identity-href';
import { IDENTITY_NAME } from '@/features/data/kerberos-identities/identity-model';
import { EntityRef } from '@/features/references/entity-ref';
import { connectionKeys, patchConnection, type ContractConnection } from './connection-api';
import {
  conversionInput,
  conversionPlan,
  convertedConnection,
  convertedName,
  isKerberosType,
  legacyKerberos,
} from './connection-kerberos';

const linkClass = 'text-signal-text underline underline-offset-2';

/**
 * Under a connection's form: where the project's Kerberos identities are managed, and the creation link
 * (ADR 0114, K2). The kerberized types (HDFS, Hive metastore, Kafka) point to an identity through the selector.
 */
export function KerberosIdentityHint({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t } = useTranslation();
  return (
    <p
      className="flex flex-wrap items-center gap-x-3 gap-y-1 text-2xs text-muted-foreground"
      data-testid="kerberos-identity-hint"
    >
      <KeyRoundIcon className="size-3.5" aria-hidden />
      <span>{t('kerberosK2.connection.hint')}</span>
      <Link
        to={identityHref.newIdentity(tenantId, projectId)}
        className={linkClass}
        data-testid="kerberos-identity-create"
      >
        {t('kerberosK2.connection.create')}
      </Link>
      <Link to={identityHref.identities(tenantId, projectId)} className={linkClass}>
        {t('kerberosK2.connection.manage')}
      </Link>
    </p>
  );
}

/** The Kerberos mode of a connection, in the Summary: the identity pointed to, or the old mode and its conversion. */
export function ConnectionKerberosRows({
  tenantId,
  projectId,
  connection,
}: {
  tenantId: string;
  projectId: string;
  connection: ContractConnection;
}) {
  const { t } = useTranslation();
  if (!isKerberosType(connection.type)) return null;
  if (connection.kerberos_identity_id)
    return (
      <DefinitionRow label={t('kerberosK2.connection.summaryIdentity')}>
        <span data-testid="connection-kerberos-identity">
          <EntityRef
            tenantId={tenantId}
            kind="kerberosIdentity"
            id={connection.kerberos_identity_id}
            scope={{ projectId }}
          />
        </span>
      </DefinitionRow>
    );
  const legacy = legacyKerberos(connection);
  if (!legacy) return null;
  return (
    <DefinitionRow label={t('kerberosK2.connection.summaryIdentity')}>
      <span className="flex flex-wrap items-center gap-2" data-testid="connection-kerberos-legacy">
        <Badge variant="warning">
          {legacy.managed
            ? t('kerberosK2.connection.summaryManaged')
            : t('kerberosK2.connection.summaryLegacy')}
        </Badge>
        {!legacy.managed && <span className="font-mono text-xs">{legacy.principal}</span>}
        {!legacy.managed && legacy.kdcs.length > 0 && (
          <span className="font-mono text-2xs text-muted-foreground">{legacy.kdcs.join(', ')}</span>
        )}
        <ConvertAction tenantId={tenantId} projectId={projectId} connection={connection} />
      </span>
    </DefinitionRow>
  );
}

function ConvertAction({
  tenantId,
  projectId,
  connection,
}: {
  tenantId: string;
  projectId: string;
  connection: ContractConnection;
}) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  return (
    <>
      <Can permission="/project/edit" resource={{ type: 'project', id: projectId }} mode="disable">
        <Button
          variant="outline"
          size="sm"
          onClick={() => setOpen(true)}
          data-testid="connection-kerberos-convert"
        >
          <ArrowRightLeftIcon aria-hidden />
          {t('kerberosK2.connection.convert.action')}
        </Button>
      </Can>
      <Dialog open={open} onOpenChange={setOpen}>
        <DialogContent data-testid="connection-convert-dialog" className="sm:max-w-xl">
          <DialogHeader>
            <DialogTitle>
              {t('kerberosK2.connection.convert.title', { name: connection.name ?? '' })}
            </DialogTitle>
            <DialogDescription>{t('kerberosK2.connection.convert.description')}</DialogDescription>
          </DialogHeader>
          {open && (
            <ConvertForm
              tenantId={tenantId}
              projectId={projectId}
              connection={connection}
              onDone={() => setOpen(false)}
            />
          )}
        </DialogContent>
      </Dialog>
    </>
  );
}

function ConvertForm({
  tenantId,
  projectId,
  connection,
  onDone,
}: {
  tenantId: string;
  projectId: string;
  connection: ContractConnection;
  onDone: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const realms = useQuery(realmsQuery(tenantId));
  const identities = useQuery(identitiesQuery(tenantId, projectId));
  const plan = conversionPlan(connection, realms.data ?? []);
  if (!plan) return null;
  const schema = z.record(z.string(), z.unknown()).superRefine((values, context) => {
    const name = typeof values['name'] === 'string' ? values['name'].trim() : '';
    if (!IDENTITY_NAME.test(name))
      context.addIssue({
        code: 'custom',
        path: ['name'],
        message: t('kerberosK2.identities.form.problems.name'),
      });
  });
  return (
    <div className="space-y-3">
      <ul className="space-y-1 text-control text-muted-foreground" data-testid="connection-convert-plan">
        {!plan.legacy.managed && (
          <li>
            {plan.realm
              ? t('kerberosK2.connection.convert.realmExisting', { realm: plan.legacy.realm })
              : t('kerberosK2.connection.convert.realmNew', {
                  realm: plan.legacy.realm,
                  kdcs: plan.legacy.kdcs.join(', '),
                })}
          </li>
        )}
        <li>
          {plan.legacy.managed
            ? t('kerberosK2.connection.convert.sourceManaged')
            : t('kerberosK2.connection.convert.sourceKeytab')}
        </li>
      </ul>
      <ResourceForm
        mode="create"
        schema={schema}
        fields={[
          {
            name: 'name',
            kind: 'text',
            label: t('kerberosK2.connection.convert.name'),
            required: true,
            wide: true,
          },
        ]}
        initialValues={{ name: convertedName(connection, identities.data ?? []) }}
        toPayload={(values) => (typeof values['name'] === 'string' ? values['name'].trim() : '')}
        onCreate={async (payload) => {
          const name = String(payload);
          let realmId = plan.realm?.id;
          if (plan.realmToCreate) {
            const created = await createRealm(plan.realmToCreate);
            realmId = created.id;
            await queryClient.invalidateQueries({ queryKey: realmKeys.all(tenantId) });
          }
          const identity = await createIdentity(projectId, conversionInput(plan, name, realmId));
          await queryClient.invalidateQueries({ queryKey: identityKeys.all(tenantId, projectId) });
          await patchConnection(
            projectId,
            connection.id ?? '',
            toJsonPatch(connection, convertedConnection(connection, identity.id ?? '')),
          );
          toast.success(
            t('kerberosK2.connection.convert.done', {
              name: connection.name ?? '',
              identity: identity.name ?? name,
            }),
          );
          onDone();
          await queryClient.invalidateQueries({ queryKey: connectionKeys.all(tenantId, projectId) });
          await queryClient.invalidateQueries({
            queryKey: connectionKeys.connection(tenantId, projectId, connection.id ?? ''),
          });
        }}
        onCancel={onDone}
        mapServerError={k2FormError(t)}
        submitLabel={t('kerberosK2.connection.convert.submit')}
        permission={{ permission: '/project/edit', resource: { type: 'project', id: projectId } }}
        testId="connection-convert-form"
      />
    </div>
  );
}
