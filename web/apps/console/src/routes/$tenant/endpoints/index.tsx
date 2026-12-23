// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { ConsoleShell } from '@/features/shell/console-shell';
import { ProjectResolver } from '@/features/shell/project-resolver';

/**
 * `/$tenant/endpoints` — "Endpoints" entry outside a project: redirects to
 * `/$tenant/projects/$projectId/endpoints` (an endpoint is held by a project in the contract).
 */
export const Route = createFileRoute('/$tenant/endpoints/')({ component: EndpointsRoute });

function EndpointsRoute() {
  const { tenant } = Route.useParams();
  const { t } = useTranslation();
  return (
    <ConsoleShell tenantId={tenant} activeItem="endpoints" crumbs={[{ label: t('nav.items.endpoints') }]}>
      <ProjectResolver tenantId={tenant} section="endpoints" />
    </ConsoleShell>
  );
}
