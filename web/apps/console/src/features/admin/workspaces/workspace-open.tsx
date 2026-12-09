// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { classifyError, errorDetail, ResourceState } from '@/components/patterns';
import { canOpen, isTransitioning, openWorkspaceSession, workspaceQuery } from './workspace-api';

/** La page d'un espace dans la console (le lien de repli de chaque état). */
const workspaceHref = (tenantId: string, workspaceId: string) =>
  `/${tenantId}/workspaces/${encodeURIComponent(workspaceId)}`;

/**
 * Ouvre un espace dans CET onglet (2026-11-08). C'est la page où l'hôte de l'espace renvoie une navigation sans
 * session (URL collée, signet, session expirée) : `https://<id>.ws.…/` → `/workspaces/<id>/open` → ici. Elle lit
 * l'espace dans le locataire de l'URL, attend qu'il tourne s'il démarre, demande la session
 * (`openWorkspaceSession`) et remplace la page par l'adresse d'ouverture. Espace absent, arrêté, refusé : un état
 * qui le dit, et le lien vers la page de l'espace (où il se démarre).
 */
export function OpenWorkspaceRedirect({
  tenantId,
  workspaceId,
  assign = (url: string) => window.location.assign(url),
}: {
  tenantId: string;
  workspaceId: string;
  /** La navigation finale (remplaçable en test). */
  assign?: (url: string) => void;
}) {
  const { t } = useTranslation();
  const workspace = useQuery(workspaceQuery(tenantId, workspaceId));
  const [failure, setFailure] = useState<unknown>(undefined);
  // Une seule demande de session : le ticket est à usage unique (et React rejoue les effets en développement).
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
