// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { useNavigate, useRouter, useRouterState } from '@tanstack/react-router';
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
import { brandBehind } from '@/features/branding/deployment-theme';
import { useDeploymentBrand } from '@/features/branding/use-deployment-brand';
import { useModuleNavEntries } from '@/modules/use-module-nav';
import { isScreen, withStepLinks } from './crumb-links';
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
import { jobCreateRule } from '@/features/jobs/job-permissions';

/**
 * Application shell of the real routes: the same `AppShell` as the design lab, wired to
 * the session, the URL's tenant and the API client. Since lot L5, each navigation entry
 * is a routed link (`nav-targets.test.ts` checks it on all of `NAV_GROUPS`).
 *
 * Entries of `project` scope (`nav.ts`: overview, jobs, workflows, triggers, connections,
 * experiments, endpoints, project AI) live **under a project**, in the "Project" block of the
 * sidebar: inside a project, they point to its URLs. Outside a project, the sidebar does not list them
 * ("No project open", "Resume …"); the ⌘K palette keeps them, on `/$tenant/<section>`, which
 * redirects to the last opened project or shows the empty state of a tenant without a project
 * (`ProjectResolver`).
 */
export function ConsoleShell({
  tenantId,
  projectId,
  activeItem,
  activeModulePage,
  crumbs,
  children,
}: {
  tenantId: string;
  /** Project of the URL (`/$tenant/projects/$projectId/…`): activates the project selector. */
  projectId?: string;
  activeItem?: NavItemId;
  /** Entry of an add-on module shown as active (`<module>/<page path>`). */
  activeModulePage?: string;
  crumbs: Crumb[];
  children: ReactNode;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const session = useSession();
  const [sidebarOpen, setSidebarOpen] = useState(true);
  const [paletteOpen, setPaletteOpen] = useState(false);
  const [agentsOpen, setAgentsOpen] = useState(false);

  // The last opened project is remembered (on this workstation) for the entries outside a project.
  useEffect(() => {
    if (projectId) rememberProject(tenantId, projectId);
  }, [tenantId, projectId]);

  // Read on every route: the project selector AND the ⌘K palette ("Projects" group) use it.
  const projects = useQuery(projectsQuery(tenantId));
  const choices: ProjectChoice[] = (projects.data?.items ?? [])
    .filter((project): project is typeof project & { id: string } => Boolean(project.id))
    .map((project) => ({ id: project.id, name: project.name ?? project.id, badge: project.badge }));
  // Changing project keeps the section (triggers and connections included: `nav-targets.ts` is authoritative);
  // from an organization entry, the overview of the chosen project is opened.
  const section: ProjectSection = (activeItem && projectSectionOf(activeItem)) ?? 'overview';
  // Set on EVERY route (feedback from Vincent of 2026-11-04): the "Project" block of the sidebar also says
  // "no project open" and offers to choose one. `openProject` exists only inside a project.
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

  // ADR 0089: "Subscription" exists only for the platform administrator of a self-hosted installation.
  const { isPlatformAdmin } = usePlatformAdmin();
  const subscriptionShown = showsSubscription(isPlatformAdmin);
  const hrefFor = (id: NavItemId) =>
    (id === 'subscription' && !subscriptionShown) || (id === 'datastoreEngines' && !isPlatformAdmin)
      ? undefined
      : navTarget(tenantId, projectId, id);

  const moduleEntries = useModuleNavEntries(tenantId, activeModulePage);
  const router = useRouter();
  const pathname = useRouterState({ select: (state) => state.location.pathname });
  const steps = withStepLinks(crumbs, pathname, activeItem && hrefFor(activeItem), isScreen(router));

  const paletteRouting: PaletteRouting = {
    hrefFor,
    contributed: moduleEntries,
    // A target carrying a query (`/search?q=`) goes through `href`: `to` only takes a path.
    onNavigate: (href) => void (href.includes('?') ? navigate({ href }) : navigate({ to: href })),
    newProjectHref: `/${tenantId}/projects/new`,
    // ADR 0102: "New workflow" opens the graph editor; outside a project, it makes the user choose one.
    newWorkflowHref: projectId
      ? `${projectHref(tenantId, projectId)}/workflows/editor`
      : `/${tenantId}/workflows/editor`,
    ...(projectId
      ? {
          newJobHref: `${projectHref(tenantId, projectId)}/jobs/new`,
          newJobRule: jobCreateRule(projectId),
        }
      : {}),
    editorHref: `/${tenantId}/editor`,
    searchHref: (query) => `/${tenantId}/search?q=${encodeURIComponent(query)}`,
    apiDocsHref: `/${tenantId}/api-docs`,
    ...(openProject ? { projectName: openProject.name } : {}),
    projects: choices.map((choice) => ({ ...choice, href: projectHref(tenantId, choice.id, section) })),
  };

  // `GET /tenants` (ALL tenants) is reserved to the platform administrator: another user gets
  // a 403 there, which the browser logs as an error on each screen ("Failed to load
  // resource", dev 2026-10-15). So we request it only for them; the others see their tenant.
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

  // Notifications and agents: pushed by the `/push` websocket (fallback: `GET /notifications`
  // every 4 s, see `notificationsQuery`); the agents are the tenant's machine identities,
  // "online" if they acted recently. This is what lights the act 7 badge while
  // the agent is talking.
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

  // F9.11: the tenant's white label (name, logo, primary color); without it, graal.
  const branding = useBranding(tenantId);
  // Behind it, the brand of the deployment theme (`GRAAL_THEME_URL`), otherwise graal's.
  const deployed = useDeploymentBrand();

  return (
    <PermissionsProvider tenantId={tenantId}>
      <AppShell
        brand={brandBehind(branding, deployed)}
        crumbs={steps}
        tenants={known.length > 0 ? known : [current]}
        tenant={current}
        project={projectSwitch}
        user={session?.user ?? { name: t('common.loading'), email: '', initials: '—' }}
        notifications={notifications}
        onMarkAllRead={markAllRead}
        now={now}
        {...(activeItem ? { activeItem } : {})}
        navHrefFor={hrefFor}
        navContributed={moduleEntries}
        // Lot L08: an entry that requires a permission on the tenant (gateway, policies) is hidden without it.
        // ADR 0089: a `self-hosted-platform` entry is hidden outside that case (nothing is rendered).
        navGuard={(item, node) =>
          item.scope === 'self-hosted-platform' ? (
            subscriptionShown ? (
              node
            ) : null
          ) : item.scope === 'platform' ? (
            // ADR 0120 (D4): the store engine policy exists only for the platform administrator.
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
