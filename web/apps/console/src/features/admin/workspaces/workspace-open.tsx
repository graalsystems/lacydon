// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { classifyError, errorDetail, ResourceState } from '@/components/patterns';
import { canOpen, isTransitioning, openWorkspaceSession, workspaceQuery } from './workspace-api';

/** The page of a workspace in the console (the fallback link of each state). */
const workspaceHref = (tenantId: string, workspaceId: string) =>
  `/${tenantId}/workspaces/${encodeURIComponent(workspaceId)}`;

/**
 * Opens a workspace in THIS tab (2026-11-08). This is the page where the workspace's host sends a navigation
 * without a session (pasted URL, bookmark, expired session): `https://<id>.ws.…/` → `/workspaces/<id>/open` →
 * here.
 * It reads the workspace in the tenant of the URL, waits for it to run if it is starting, requests the session
 * (`openWorkspaceSession`) and replaces the page with the opening address. Workspace missing, stopped, denied: a
 * state that says so, and the link to the workspace page (where it is started).
 */
export function OpenWorkspaceRedirect({
  tenantId,
  workspaceId,
  assign = (url: string) => window.location.assign(url),
}: {
  tenantId: string;
  workspaceId: string;
  /** The final navigation (replaceable in tests). */
  assign?: (url: string) => void;
}) {
  const { t } = useTranslation();
  const workspace = useQuery(workspaceQuery(tenantId, workspaceId));
  const [failure, setFailure] = useState<unknown>(undefined);
  // A single session request: the ticket is single-use (and React replays effects in development).
  const requested = useRef(false);
  const data = workspace.data;

  useEffect(() => {
    if (requested.current || !canOpen(data)) return;
    requested.current = true;
    openWorkspaceSession(workspaceId, data.public_url).then(assign, setFailure);
  }, [data, workspaceId, assign]);

  const back = (
    <a href={workspaceHref(tenantId, workspaceId)} className="text-primary-text hover:underline">
      {t('admin.workspaces.openPage.toWorkspace')}
    </a>
  );
  const toList = (
    <a href={`/${tenantId}/workspaces`} className="text-primary-text hover:underline">
      {t('admin.workspaces.openPage.toList')}
    </a>
  );

  if (workspace.isError) {
    const kind = classifyError(workspace.error);
    return kind === 'not-found' ? (
      <ResourceState
        kind="not-found"
        title={t('admin.workspaces.openPage.notFound')}
        description={t('admin.workspaces.openPage.notFoundHint', { tenant: tenantId })}
        action={toList}
      />
    ) : (
      <ResourceState
        kind={kind}
        error={workspace.error}
        detail={errorDetail(workspace.error)}
        action={toList}
      />
    );
  }
  if (failure !== undefined) {
    return (
      <ResourceState
        kind={classifyError(failure)}
        title={t('admin.workspaces.openFailed')}
        error={failure}
        detail={errorDetail(failure)}
        action={back}
      />
    );
  }
  // The cluster of the workspace does not answer: saying “stopped” would be a guess.
  if (data?.status === 'unknown') {
    return (
      <ResourceState
        kind="busy"
        title={t('admin.workspaces.openPage.unknown', { name: data.name ?? workspaceId })}
        description={t('admin.workspaces.openPage.unknownHint')}
        action={back}
      />
    );
  }
  if (data && !canOpen(data) && !isTransitioning(data.status)) {
    return (
      <ResourceState
        kind="empty"
        title={t('admin.workspaces.openPage.notRunning', { name: data.name ?? workspaceId })}
        description={t('admin.workspaces.openPage.notRunningHint')}
        action={back}
      />
    );
  }
  return (
    <div className="p-6" data-testid="workspace-opening">
      <p className="text-sm text-muted-foreground">
        {data && isTransitioning(data.status)
          ? t('admin.workspaces.openPage.starting', { name: data.name ?? workspaceId })
          : t('admin.workspaces.openPage.opening')}
      </p>
    </div>
  );
}
