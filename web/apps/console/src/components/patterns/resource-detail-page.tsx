// SPDX-License-Identifier: Apache-2.0
import { Link } from '@tanstack/react-router';
import { ArrowLeftIcon } from 'lucide-react';
import { useMemo, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Button } from '@/components/ui/button';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import { Can } from './can';
import { classifyError, errorDetail } from './errors';
import { PageHeader } from './page-header';
import { usePermission, type ResourceRef } from './permissions';
import { ResourceState } from './resource-state';

/**
 * Pattern `ResourceDetailPage` — en-tête, onglets, actions, chargement, erreur, 404 lisible.
 *
 * Deux invariants qui viennent des briefs de portage :
 *   - **le contenu d'un onglet n'est construit que lorsqu'il est actif** (`content` est une
 *     fonction). Le legacy faisait pareil avec `clrIfActive` ; sans ça, l'écran « Job — détail »
 *     déclenche 6 requêtes dont 5 inutiles à l'ouverture ;
 *   - un onglet dont la fonction est coupée affiche « fonction indisponible » **dans l'onglet**,
 *     il ne disparaît pas de la barre : l'utilisateur doit voir que la fonction existe et pourquoi
 *     elle ne répond pas.
 */
export type DetailTab = {
  id: string;
  /** Déjà traduit. */
  label: string;
  content: () => ReactNode;
  /** Droit requis pour voir l'onglet — absent du DOM sans ce droit. */
  permission?: string;
  resource?: ResourceRef;
  badge?: ReactNode;
};

export type DetailQueryState = { isPending: boolean; error?: unknown; found?: boolean };

export function ResourceDetailPage({
  title,
  description,
  meta,
  status,
  actions,
  backTo,
  backLabel,
  state,
  tabs,
  activeTab,
  onTabChange,
  permission,
  testId = 'resource-detail',
}: {
  title: ReactNode;
  description?: ReactNode;
  meta?: ReactNode;
  /** `StatusBadge` ou équivalent, posé à côté du titre. */
  status?: ReactNode;
  actions?: ReactNode;
  backTo?: string;
  backLabel?: string;
  state: DetailQueryState;
  tabs: DetailTab[];
  activeTab: string;
  onTabChange: (id: string) => void;
  permission?: { permission: string; resource: ResourceRef };
  testId?: string;
}) {
  const { t } = useTranslation();
  const access = usePermission(permission?.permission, permission?.resource);

  const back = backTo ? (
    <Button variant="ghost" size="sm" asChild>
      <Link to={backTo}>
        <ArrowLeftIcon />
        {backLabel ?? t('patterns.detail.back')}
      </Link>
    </Button>
  ) : null;

  if (permission && !access.allowed) {
    return <ResourceState kind={access.pending ? 'loading' : 'forbidden'} action={back} />;
  }
  if (state.isPending) return <ResourceState kind="loading" rows={4} />;
  if (state.error) {
    return (
      <ResourceState
        kind={classifyError(state.error)}
        detail={errorDetail(state.error)}
        error={state.error}
        action={back}
      />
    );
  }
  if (state.found === false) return <ResourceState kind="not-found" action={back} />;

  return (
    <div className="flex h-full min-h-0 flex-col" data-testid={testId}>
      <div className="space-y-4 px-6 pt-5 pb-0">
        {back}
        <PageHeader
          title={title}
          {...(description === undefined ? {} : { description })}
          meta={
            <span className="flex items-center gap-2">
              {status}
              {meta}
            </span>
          }
          {...(actions === undefined ? {} : { actions })}
        />
      </div>

      <Tabs
        value={activeTab}
        onValueChange={onTabChange}
        className="min-h-0 flex-1 gap-0"
        data-testid={`${testId}-tabs`}
      >
        <TabsList variant="line" className="mt-3 h-9 w-full justify-start gap-1 border-b px-6">
          {tabs.map((tab) => (
            <TabTrigger key={tab.id} tab={tab} />
          ))}
        </TabsList>
        {tabs.map((tab) => (
          <TabsContent key={tab.id} value={tab.id} className="min-h-0 overflow-auto px-6 py-5">
            <LazyTabContent tab={tab} active={activeTab === tab.id} />
          </TabsContent>
        ))}
      </Tabs>
    </div>
  );
}

function TabTrigger({ tab }: { tab: DetailTab }) {
  const trigger = (
    <TabsTrigger value={tab.id} className="flex-none px-2.5" data-testid={`tab-${tab.id}`}>
      {tab.label}
      {tab.badge}
    </TabsTrigger>
  );
  if (!tab.permission || !tab.resource) return trigger;
  return (
    <Can permission={tab.permission} resource={tab.resource}>
      {trigger}
    </Can>
  );
}

/** `content()` n'est appelé que pour l'onglet actif : une requête par onglet ouvert, pas six. */
function LazyTabContent({ tab, active }: { tab: DetailTab; active: boolean }) {
  const rendered = useMemo(() => (active ? tab.content() : null), [active, tab]);
  return <>{rendered}</>;
}
