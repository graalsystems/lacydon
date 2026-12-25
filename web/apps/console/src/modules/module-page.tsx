// SPDX-License-Identifier: Apache-2.0
import { createElement, Suspense } from 'react';
import { classifyError, errorDetail, ResourceState, usePermission } from '@/components/patterns';
import type { Crumb } from '@/components/shell/types';
import { ConsoleShell } from '@/features/shell/console-shell';
import { useModuleTexts } from './i18n';
import { lazyComponent } from './lazy';
import { findPage } from './registry';
import type { ConsolePage } from './types';
import { useServerModules } from './use-server-modules';

/** `/<tenant>/modules/<module>/…`: the screen of an add-on module, inside the shell of the console. */
export function ModulePage({ tenantId, moduleId, url }: { tenantId: string; moduleId: string; url: string }) {
  const texts = useModuleTexts();
  const found = findPage(moduleId, url);
  if (!found)
    return (
      <ConsoleShell tenantId={tenantId} crumbs={[]}>
        <ResourceState kind="not-found" />
      </ConsoleShell>
    );
  const { page, rest } = found;
  const crumbs: Crumb[] = [
    { label: texts(moduleId)(page.labelKey) },
    ...(rest ? [{ label: rest, mono: true }] : []),
  ];
  return (
    <ConsoleShell tenantId={tenantId} activeModulePage={`${moduleId}/${page.path}`} crumbs={crumbs}>
      <ModuleScreen tenantId={tenantId} moduleId={moduleId} page={page} path={rest} />
    </ConsoleShell>
  );
}

/** Inside the shell: the permissions are those it provides. */
function ModuleScreen({
  tenantId,
  moduleId,
  page,
  path,
}: {
  tenantId: string;
  moduleId: string;
  page: ConsolePage;
  path: string;
}) {
  const server = useServerModules(tenantId);
  const access = usePermission(page.permission, { type: 'tenant', id: tenantId });
  if (server.isPending) return <ResourceState kind="loading" rows={4} />;
  if (server.error)
    return (
      <ResourceState
        kind={classifyError(server.error)}
        detail={errorDetail(server.error)}
        error={server.error}
      />
    );
  if (!server.offers(moduleId, page.feature)) return <ResourceState kind="unavailable" />;
  if (page.permission && !access.allowed)
    return <ResourceState kind={access.pending ? 'loading' : 'forbidden'} />;
  return (
    <Suspense fallback={<ResourceState kind="loading" rows={4} />}>
      {createElement(lazyComponent(page.component), { tenantId, path })}
    </Suspense>
  );
}
