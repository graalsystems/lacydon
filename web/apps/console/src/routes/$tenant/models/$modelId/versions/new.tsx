// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { createFileRoute } from '@tanstack/react-router';
import { useTranslation } from 'react-i18next';
import { modelQuery } from '@/features/ml/models/model-api';
import {
  ModelVersionCreatePage,
  type VersionOriginSearch,
} from '@/features/ml/models/model-version-create-page';
import { ConsoleShell } from '@/features/shell/console-shell';
import { searchText } from '@/lib/valid-search';

/**
 * New version of a model. Coming from a run ("Register a version"), it carries its source
 * run in the URL: `?run=&experiment=&project=`.
 */
export const Route = createFileRoute('/$tenant/models/$modelId/versions/new')({
  validateSearch: (search: Record<string, unknown>): VersionOriginSearch => {
    const run = searchText(search['run']);
    const experiment = searchText(search['experiment']);
    const project = searchText(search['project']);
    return {
      ...(run ? { run } : {}),
      ...(experiment ? { experiment } : {}),
      ...(project ? { project } : {}),
    };
  },
  component: NewVersionRoute,
});

function NewVersionRoute() {
  const { tenant, modelId } = Route.useParams();
  const origin = Route.useSearch();
  const { t } = useTranslation();
  const model = useQuery(modelQuery(tenant, modelId));
  return (
    <ConsoleShell
      tenantId={tenant}
      activeItem="models"
      crumbs={[
        { label: t('nav.items.models') },
        { label: model.data?.name ?? modelId, mono: true },
        { label: t('ml.versions.new') },
      ]}
    >
      <ModelVersionCreatePage tenantId={tenant} modelId={modelId} origin={origin} />
    </ConsoleShell>
  );
}
