// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { ExperimentCreatePage } from '@/features/ml/experiments/experiment-create-page';
import { ConsoleShell } from '@/features/shell/console-shell';

/** New experiment (porting README #80). Static segment: wins over `$experimentId`. */
export const Route = createFileRoute('/$tenant/projects/$projectId/experiments/new')({
  component: NewExperimentRoute,
});

function NewExperimentRoute() {
  const { tenant, projectId } = Route.useParams();
  const { t } = useTranslation();
  return (
    <ConsoleShell
      tenantId={tenant}
      projectId={projectId}
      activeItem="experiments"
      crumbs={[{ label: t('nav.items.experiments') }, { label: t('ml.experiments.newTitle') }]}
    >
      <ExperimentCreatePage tenantId={tenant} projectId={projectId} />
    </ConsoleShell>
  );
}
