// SPDX-License-Identifier: Apache-2.0
import { createFileRoute } from '@tanstack/react-router';
import { ModulePage } from '@/modules/module-page';

/** Pages of the add-on modules built into this console (ADR 0130); the rest of the URL is theirs. */
export const Route = createFileRoute('/$tenant/modules/$moduleId/$')({
  component: ModuleRoute,
});

function ModuleRoute() {
  const { tenant, moduleId, _splat } = Route.useParams();
  return <ModulePage tenantId={tenant} moduleId={moduleId} url={_splat ?? ''} />;
}
