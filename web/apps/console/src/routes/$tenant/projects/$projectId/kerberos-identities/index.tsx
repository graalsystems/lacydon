// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { IdentitiesPage } from '@/features/data/kerberos-identities/identity-pages';
import { ConsoleShell } from '@/features/shell/console-shell';

/** Kerberos identities of a project (ADR 0114, lot K2): `GET /projects/{projectId}/kerberos-identities`. */
export const Route = createFileRoute('/$tenant/projects/$projectId/kerberos-identities/')({
  component: IdentitiesRoute,
});

function IdentitiesRoute() {
  const { tenant, projectId } = Route.useParams();
  const { t } = useTranslation();
  return (
    <ConsoleShell
      tenantId={tenant}
      projectId={projectId}
      activeItem="kerberosIdentities"
      crumbs={[{ label: t('nav.items.kerberosIdentities') }]}
    >
      <IdentitiesPage tenantId={tenant} projectId={projectId} />
    </ConsoleShell>
  );
}
