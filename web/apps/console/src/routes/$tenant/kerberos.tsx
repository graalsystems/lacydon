// SPDX-License-Identifier: Apache-2.0
import { createFileRoute, useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { KerberosAdminPage } from '@/features/admin/kerberos/kerberos-admin-page';
import { isKerberosTab, type KerberosTab } from '@/features/admin/kerberos/kerberos-tabs';
import { ConsoleShell } from '@/features/shell/console-shell';

/**
 * Kerberos du locataire (ADR 0114) — onglet « KDC géré » (KG2e : `GET|POST|PATCH|DELETE /kerberos/kdc`,
 * `…/principals`, révocation, keytab d'un service) et onglet « Realms » (lot K2 : `/kerberos/realms`), `?tab=realms`
 * (le premier ne l'écrit pas). La carte du membre est dans son profil (`/$tenant/me?tab=kerberos`).
 */
export const Route = createFileRoute('/$tenant/kerberos')({
  validateSearch: (search: Record<string, unknown>): { tab?: Exclude<KerberosTab, 'kdc'> } =>
    isKerberosTab(search['tab']) && search['tab'] !== 'kdc' ? { tab: search['tab'] } : {},
  component: KerberosRoute,
});

function KerberosRoute() {
  const { tenant } = Route.useParams();
  const { tab = 'kdc' } = Route.useSearch();
  const navigate = useNavigate({ from: Route.fullPath });
  const { t } = useTranslation();
  return (
    <ConsoleShell tenantId={tenant} activeItem="kerberos" crumbs={[{ label: t('kerberos.title') }]}>
      <KerberosAdminPage
        tenantId={tenant}
        tab={tab}
        onTabChange={(next) => void navigate({ search: next === 'kdc' ? {} : { tab: next }, replace: true })}
      />
    </ConsoleShell>
  );
}
