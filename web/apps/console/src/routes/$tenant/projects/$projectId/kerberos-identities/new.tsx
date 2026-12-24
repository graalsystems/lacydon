// SPDX-License-Identifier: Apache-2.0
import { createFileRoute, useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { isIdentitySource, type IdentitySource } from '@/features/data/kerberos-identities/identity-api';
import { IdentityCreatePage } from '@/features/data/kerberos-identities/identity-pages';
import { ConsoleShell } from '@/features/shell/console-shell';

/**
 * New Kerberos identity (ADR 0114, lot K2). The source lives in the URL (`?source=password`); the first
 * one (`keytab`) does not write it.
 */
export const Route = createFileRoute('/$tenant/projects/$projectId/kerberos-identities/new')({
  validateSearch: (search: Record<string, unknown>): { source?: Exclude<IdentitySource, 'keytab'> } =>
    isIdentitySource(search['source']) && search['source'] !== 'keytab' ? { source: search['source'] } : {},
  component: NewIdentityRoute,
});

function NewIdentityRoute() {
  const { tenant, projectId } = Route.useParams();
  const { source = 'keytab' } = Route.useSearch();
  const navigate = useNavigate({ from: Route.fullPath });
  const { t } = useTranslation();
  return (
    <ConsoleShell
      tenantId={tenant}
      projectId={projectId}
      activeItem="kerberosIdentities"
      crumbs={[{ label: t('nav.items.kerberosIdentities') }, { label: t('kerberosK2.identities.newTitle') }]}
    >
      <IdentityCreatePage
        tenantId={tenant}
        projectId={projectId}
        source={source}
        onSourceChange={(next) =>
          void navigate({ search: next === 'keytab' ? {} : { source: next }, replace: true })
        }
      />
    </ConsoleShell>
  );
}
