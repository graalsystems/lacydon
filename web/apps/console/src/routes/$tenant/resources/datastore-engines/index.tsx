// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { DataStoreEnginesPage } from '@/features/admin/datastore-engines/datastore-engine-pages';
import { ConsoleShell } from '@/features/shell/console-shell';

/** Politique des moteurs de magasins gérés (ADR 0120, D4) : administrateur de la plateforme seulement. */
export const Route = createFileRoute('/$tenant/resources/datastore-engines/')({ component: EnginesRoute });

function EnginesRoute() {
  const { tenant } = Route.useParams();
  const { t } = useTranslation();
  return (
    <ConsoleShell
      tenantId={tenant}
      activeItem="datastoreEngines"
      crumbs={[{ label: t('nav.items.datastoreEngines') }]}
    >
      <DataStoreEnginesPage tenantId={tenant} />
    </ConsoleShell>
  );
}
