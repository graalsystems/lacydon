// SPDX-License-Identifier: Apache-2.0
import { createFileRoute, useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { KerberosAdminPage } from '@/features/admin/kerberos/kerberos-admin-page';
import { isKerberosTab, type KerberosTab } from '@/features/admin/kerberos/kerberos-tabs';
import { ConsoleShell } from '@/features/shell/console-shell';

/**
 * Kerberos of the tenant (ADR 0114) — "Managed KDC" tab (KG2e: `GET|POST|PATCH|DELETE /kerberos/kdc`,
 * `…/principals`, revocation, keytab of a service) and "Realms" tab (lot K2: `/kerberos/realms`), `?tab=realms`
 * (the first does not write it). The member's card is in their profile (`/$tenant/me?tab=kerberos`).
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
