// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { useEffect, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { useNotificationsPush } from '@/api/push';
import { identitiesQuery, notificationsQuery, projectsQuery, tenantsQuery } from '@/api/queries';
import { Can, PermissionsProvider } from '@/components/patterns';
import { AppShell } from '@/components/shell/app-shell';
import type { PaletteRouting } from '@/components/shell/command-palette';
import type { NavItemId } from '@/components/shell/nav';
import type { AppNotification, Crumb, ProjectChoice, ProjectSwitch, Tenant } from '@/components/shell/types';
import { signOut, useSession } from '@/auth/auth-store';
import { usePlatformAdmin } from '@/auth/use-platform-admin';
import { runtimeEnv } from '@/lib/env';
import { useBranding } from '@/features/branding/use-branding';
import { useDeploymentBrand } from '@/features/branding/use-deployment-brand';
import {
  projectHref,
  recallProject,
  rememberProject,
  rememberedOrOnlyProject,
  type ProjectSection,
} from './current-project';
import { showsSubscription } from '@/features/admin/subscription/subscription-model';
import { navTarget, projectSectionOf } from './nav-targets';
import { toAgentConnections, toAgentEvents, toAppNotifications } from './live-agents';
import { useSeenNotifications } from './use-seen-notifications';

/**
 * Coquille applicative des routes réelles : la même `AppShell` que le design lab, branchée sur
 * la session, le tenant de l'URL et le client API. Depuis le lot L5, chaque entrée de navigation
 * est un lien routé (`nav-targets.test.ts` le vérifie sur tout `NAV_GROUPS`).
 *
 * Les entrées de portée `project` (`nav.ts` : vue d'ensemble, jobs, workflows, déclencheurs, connexions,
 * expériences, endpoints, IA du projet) vivent **sous un projet**, dans le bloc « Projet » de la barre
 * latérale : dans un projet, elles pointent sur ses URL. Hors projet, la barre latérale ne les liste pas
 * (« Aucun projet ouvert », « Reprendre … ») ; la palette ⌘K les garde, sur `/$tenant/<section>`, qui
 * redirige vers le dernier projet ouvert ou montre l'état vide d'un tenant sans projet (`ProjectResolver`).
 */
export function ConsoleShell({
  tenantId,
  projectId,
  activeItem,
  crumbs,
  children,
}: {
  tenantId: string;
  /** Projet de l'URL (`/$tenant/projects/$projectId/…`) : active le sélecteur de projet. */
  projectId?: string;
  activeItem?: NavItemId;
  crumbs: Crumb[];
  children: ReactNode;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const session = useSession();
  const [sidebarOpen, setSidebarOpen] = useState(true);
  const [paletteOpen, setPaletteOpen] = useState(false);
  const [agentsOpen, setAgentsOpen] = useState(false);

  // Le dernier projet ouvert est retenu (sur ce poste) pour les entrées hors projet.
  useEffect(() => {
    if (projectId) rememberProject(tenantId, projectId);
  }, [tenantId, projectId]);

  // Lus sur toute route : le sélecteur de projet ET la palette ⌘K (groupe « Projets ») s'en servent.
  const projects = useQuery(projectsQuery(tenantId));
  const choices: ProjectChoice[] = (projects.data?.items ?? [])
    .filter((project): project is typeof project & { id: string } => Boolean(project.id))
    .map((project) => ({ id: project.id, name: project.name ?? project.id, badge: project.badge }));
  // Changer de projet garde la section (déclencheurs et connexions compris : `nav-targets.ts` fait foi) ;
  // depuis une entrée de l'organisation, on ouvre la vue d'ensemble du projet choisi.
  const section: ProjectSection = (activeItem && projectSectionOf(activeItem)) ?? 'overview';
  // Posé sur TOUTE route (retour de Vincent du 2026-11-04) : le bloc « Projet » de la barre latérale dit
  // aussi « aucun projet ouvert » et propose d'en choisir un. `openProject` n'existe que dans un projet.
  const openProject = projectId
    ? (choices.find((choice) => choice.id === projectId) ?? { id: projectId, name: projectId })
    : undefined;
  const resumeId = openProject
    ? undefined
    : rememberedOrOnlyProject(
        choices.map((choice) => choice.id),
        recallProject(tenantId),
      );
  const resume = choices.find((choice) => choice.id === resumeId);
  const projectSwitch: ProjectSwitch = {
    current: openProject,
    ...(resume ? { resume: { ...resume, href: projectHref(tenantId, resume.id) } } : {}),
    projects: choices,
    onSelect: (project) => void navigate({ to: projectHref(tenantId, project.id, section) }),
    onShowAll: () => void navigate({ to: `/${tenantId}/projects` }),
  };

  // ADR 0089 : « Abonnement » n'existe que pour l'administrateur de la plateforme d'une installation self-hosted.
  const { isPlatformAdmin } = usePlatformAdmin();
  const subscriptionShown = showsSubscription(isPlatformAdmin);
  const hrefFor = (id: NavItemId) =>
    (id === 'subscription' && !subscriptionShown) || (id === 'datastoreEngines' && !isPlatformAdmin)
      ? undefined
      : navTarget(tenantId, projectId, id);

  const paletteRouting: PaletteRouting = {
    hrefFor,
    // Une cible porteuse d'une query (`/search?q=`) passe par `href` : `to` ne prend qu'un chemin.
    onNavigate: (href) => void (href.includes('?') ? navigate({ href }) : navigate({ to: href })),
    newProjectHref: `/${tenantId}/projects/new`,
    // ADR 0102 : « Nouveau workflow » ouvre l'éditeur de graphe ; hors projet, il fait choisir le projet.
    newWorkflowHref: projectId
      ? `${projectHref(tenantId, projectId)}/workflows/editor`
      : `/${tenantId}/workflows/editor`,
    ...(projectId ? { newJobHref: `${projectHref(tenantId, projectId)}/jobs/new` } : {}),
    editorHref: `/${tenantId}/editor`,
    searchHref: (query) => `/${tenantId}/search?q=${encodeURIComponent(query)}`,
    apiDocsHref: `/${tenantId}/api-docs`,
    ...(openProject ? { projectName: openProject.name } : {}),
    projects: choices.map((choice) => ({ ...choice, href: projectHref(tenantId, choice.id, section) })),
  };

  // `GET /tenants` (TOUS les locataires) est réservée à l'administrateur de la plateforme : un autre
  // utilisateur y prend 403, que le navigateur journalise en erreur à chaque écran (« Failed to load
  // resource », dev 2026-10-15). On ne la demande donc qu'à lui ; les autres voient leur locataire.
  const tenants = useQuery({ ...tenantsQuery(), enabled: isPlatformAdmin });
  const known: Tenant[] = (tenants.data ?? [])
    .filter((tenant): tenant is { id: string; name: string; realm: string } =>
      Boolean(tenant.id && tenant.name && tenant.realm),
    )
    .map((tenant) => ({ id: tenant.id, name: tenant.name, realm: tenant.realm }));
  const current: Tenant = known.find((tenant) => tenant.id === tenantId) ?? {
    id: tenantId,
    name: tenantId,
    realm: session?.realm ?? tenantId,
  };

  // Notifications et agents : poussées par le websocket `/push` (repli : `GET /notifications`
  // toutes les 4 s, voir `notificationsQuery`) ; les agents sont les identités machine du tenant,
  // « en ligne » si elles ont agi récemment. C'est ce qui allume le badge de l'acte 7 pendant que
  // l'agent parle.
  useNotificationsPush(tenantId);
  const now = new Date();
  const notificationsFeed = useQuery(notificationsQuery(tenantId));
  const identities = useQuery(identitiesQuery(tenantId));
  const { seen, markAllRead: markFeedRead } = useSeenNotifications();
  const feed = notificationsFeed.data ?? [];
  const notifications: AppNotification[] = toAppNotifications(feed, seen, now);
  const agents = toAgentConnections(identities.data ?? [], feed, now);
  const agentEvents = toAgentEvents(feed, now);
  const markAllRead = () => markFeedRead(feed);

  // F9.11 : la marque blanche du locataire (nom, logo, couleur principale) ; sans elle, graal.
  const branding = useBranding(tenantId);
  // Derrière elle, la marque du thème de déploiement (`GRAAL_THEME_URL`), sinon celle de graal.
  const deployed = useDeploymentBrand();

  return (
    <PermissionsProvider tenantId={tenantId}>
      <AppShell
        brand={{
          name: branding.brandName ?? deployed?.brandName,
          logoUrl: branding.logoUrl ?? deployed?.logoUrl,
        }}
        crumbs={crumbs}
        tenants={known.length > 0 ? known : [current]}
        tenant={current}
        project={projectSwitch}
        user={session?.user ?? { name: t('common.loading'), email: '', initials: '—' }}
        notifications={notifications}
        onMarkAllRead={markAllRead}
        now={now}
        {...(activeItem ? { activeItem } : {})}
        navHrefFor={hrefFor}
        // Lot L08 : une entrée qui exige un droit sur le locataire (passerelle, politiques) est masquée sans lui.
        // ADR 0089 : une entrée `self-hosted-platform` est masquée hors de ce cas (rien n'est rendu).
        navGuard={(item, node) =>
          item.scope === 'self-hosted-platform' ? (
            subscriptionShown ? (
              node
            ) : null
          ) : item.scope === 'platform' ? (
            // ADR 0120 (D4) : la politique des moteurs de magasins n'existe que pour l'administrateur de la plateforme.
            isPlatformAdmin ? (
              node
            ) : null
          ) : item.permission ? (
            <Can permission={item.permission} resource={{ type: 'tenant', id: tenantId }}>
              {node}
            </Can>
          ) : (
            node
          )
        }
        sidebarOpen={sidebarOpen}
        onSidebarOpenChange={setSidebarOpen}
        paletteOpen={paletteOpen}
        onPaletteOpenChange={setPaletteOpen}
        agentsOpen={agentsOpen}
        onAgentsOpenChange={setAgentsOpen}
        agents={agents}
        agentEvents={agentEvents}
        mcpUrl={runtimeEnv().mcpUrl}
        mcpTenantId={tenantId}
        recent={[]}
        paletteRouting={{ ...paletteRouting, tenantName: current.name }}
        onSelectTenant={(tenant) => void navigate({ to: `/${tenant.id}/overview` })}
        onSignOut={() => void signOut(current.id, current.realm)}
        onOpenProfile={(tab) =>
          void navigate({ to: `/${tenantId}/me`, search: tab === 'feed' ? {} : { tab } })
        }
        onOpenPreferences={() => void navigate({ to: `/${tenantId}/preferences` })}
        onOpenApiDocs={() => void navigate({ to: `/${tenantId}/api-docs` })}
      >
        {children}
      </AppShell>
    </PermissionsProvider>
  );
}
