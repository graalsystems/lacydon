// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { ConsoleShell } from '@/features/shell/console-shell';
import { ProjectResolver } from '@/features/shell/project-resolver';

/**
 * `/$tenant/kerberos-identities` — entrée « Identités Kerberos » hors projet : redirige vers
 * `/$tenant/projects/$projectId/kerberos-identities` (une identité est portée par un projet au contrat, ADR 0114 K2).
 */
export const Route = createFileRoute('/$tenant/kerberos-identities/')({ component: IdentitiesRoute });

function IdentitiesRoute() {
  const { tenant } = Route.useParams();
  const { t } = useTranslation();
  return (
    <ConsoleShell
      tenantId={tenant}
      activeItem="kerberosIdentities"
      crumbs={[{ label: t('nav.items.kerberosIdentities') }]}
    >
      <ProjectResolver tenantId={tenant} section="kerberosIdentities" />
    </ConsoleShell>
  );
}
