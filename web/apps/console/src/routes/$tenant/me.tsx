// SPDX-License-Identifier: Apache-2.0
import { createFileRoute, useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { ProfilePage } from '@/features/social/profile-page';
import { isProfileTab, type ProfileTab } from '@/features/social/profile-tabs';
import { ConsoleShell } from '@/features/shell/console-shell';

/**
 * Profile of the current user (social panel): "My feed" and "Following", opened by the user
 * menu. The tab lives in the URL (`?tab=following`); the first does not write it.
 */
export const Route = createFileRoute('/$tenant/me')({
  validateSearch: (search: Record<string, unknown>): { tab?: ProfileTab } =>
    isProfileTab(search['tab']) && search['tab'] !== 'feed' ? { tab: search['tab'] } : {},
  component: ProfileRoute,
});

function ProfileRoute() {
  const { tenant } = Route.useParams();
  const { tab = 'feed' } = Route.useSearch();
  const navigate = useNavigate({ from: Route.fullPath });
  const { t } = useTranslation();
  return (
    <ConsoleShell tenantId={tenant} crumbs={[{ label: t('topbar.profile') }]}>
      <ProfilePage
        tenantId={tenant}
        tab={tab}
        onTabChange={(next) => void navigate({ search: next === 'feed' ? {} : { tab: next }, replace: true })}
      />
    </ConsoleShell>
  );
}
