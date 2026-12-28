// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { createFileRoute, useNavigate } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { experimentQuery } from '@/features/ml/experiments/experiment-api';
import { RunComparePage } from '@/features/ml/experiments/run-compare-page';
import { ConsoleShell } from '@/features/shell/console-shell';
import { searchText } from '@/lib/valid-search';

/**
 * Run comparison (act 6). The selection lives in the URL (`?runs=a,b`; a freed slot
 * is written empty, `?runs=,b` — see `compare-selection.ts`): a comparison is shared with a link.
 */
export const Route = createFileRoute('/$tenant/projects/$projectId/experiments/$experimentId/compare')({
  validateSearch: (search: Record<string, unknown>): { runs?: string } => {
    const runs = searchText(search['runs']);
    // Written empty, it is a choice: no run at all.
    return runs || search['runs'] === '' ? { runs } : {};
  },
  component: CompareRoute,
});

function CompareRoute() {
  const { tenant, projectId, experimentId } = Route.useParams();
  const { runs } = Route.useSearch();
  const navigate = useNavigate({ from: Route.fullPath });
  const { t } = useTranslation();
  const experiment = useQuery(experimentQuery(tenant, projectId, experimentId));
  return (
    <ConsoleShell
      tenantId={tenant}
      projectId={projectId}
      activeItem="experiments"
      crumbs={[
        { label: t('nav.items.experiments') },
        { label: experiment.data?.name ?? experimentId },
        { label: t('ml.compare.crumb') },
      ]}
    >
      <RunComparePage
        tenantId={tenant}
        projectId={projectId}
        experimentId={experimentId}
        runsParam={runs}
        onSelectionChange={(next) => void navigate({ search: { runs: next }, replace: true })}
      />
    </ConsoleShell>
  );
}
