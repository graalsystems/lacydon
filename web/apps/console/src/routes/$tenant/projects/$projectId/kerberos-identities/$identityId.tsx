// SPDX-License-Identifier: Apache-2.0
import { createFileRoute, useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { isIdentityTab, type IdentityTab } from '@/features/data/kerberos-identities/identity-href';
import { IdentityDetailPage } from '@/features/data/kerberos-identities/identity-pages';
import { EntityName } from '@/features/references/entity-ref';
import { ConsoleShell } from '@/features/shell/console-shell';

/** Détail d'une identité Kerberos (ADR 0114, lot K2). L'onglet vit dans l'URL (`?tab=definition`). */
export const Route = createFileRoute('/$tenant/projects/$projectId/kerberos-identities/$identityId')({
  validateSearch: (search: Record<string, unknown>): { tab?: Exclude<IdentityTab, 'summary'> } =>
    isIdentityTab(search['tab']) && search['tab'] !== 'summary' ? { tab: search['tab'] } : {},
  component: IdentityRoute,
});

function IdentityRoute() {
  const { tenant, projectId, identityId } = Route.useParams();
  const { tab = 'summary' } = Route.useSearch();
  const navigate = useNavigate({ from: Route.fullPath });
  const { t } = useTranslation();
  return (
    <ConsoleShell
      tenantId={tenant}
      projectId={projectId}
      activeItem="kerberosIdentities"
      crumbs={[
        { label: t('nav.items.kerberosIdentities') },
        {
          label: (
            <EntityName tenantId={tenant} kind="kerberosIdentity" id={identityId} scope={{ projectId }} />
          ),
        },
      ]}
    >
      <IdentityDetailPage
        tenantId={tenant}
        projectId={projectId}
        identityId={identityId}
        tab={tab}
        onTabChange={(next) =>
          void navigate({ search: next === 'summary' ? {} : { tab: next }, replace: true })
        }
      />
    </ConsoleShell>
  );
}
