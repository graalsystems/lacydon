// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { ShieldPlusIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { createAssignment, type ContractIdentity } from '@/api/contract';
import { projectsQuery, queryKeys, rolesQuery } from '@/api/queries';
import { useSession } from '@/auth/auth-store';
import {
  AgentBadge,
  ResourceDetailPage,
  ResourceForm,
  type DetailTab,
  type FormValues,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { DefinitionList, DefinitionRow } from '@/features/data/definition';
import { runtimeEnv } from '@/lib/env';
import { formatRelative } from '@/lib/format';
import {
  accessHref,
  accessKeys,
  applicationQuery,
  deleteApplication,
  deleteIdentity,
  identityQuery,
  membersQuery,
  patchIdentity,
  type ContractApplication,
  type TokenKind,
} from '../access-api';
import {
  tokenEditSchema,
  tokenIdentityFields,
  tokenRightsFields,
  tokenRightsSchema,
  toTokenEditPayload,
  toTokenGrant,
} from '../access-forms';
import type { TokenTab } from '../access-tabs';
import { PrincipalRights } from '../assignment-lists';
import { CopyValue } from '../copy-value';
import { DeleteAction } from '../delete-action';
import { ConnectSteps } from './token-reveal';
import { tokenEndpoint } from './token-snippets';

/**
 * Détail d'un jeton : jeton d'agent (`/identities/{id}`) ou jeton API (`/applications/{id}`).
 * Le secret n'est JAMAIS réaffiché — le backend le renverrait pourtant (`access-api.ts`).
 *
 *   - Résumé : identifiant client, sorte, propriétaire, et les deux extraits pour brancher un agent.
 *   - Droits (agent seulement) : ses affectations, leur révocation (acte 7b), et l'octroi d'un rôle
 *     sur un projet. Un jeton API n'a pas cet onglet : il agit avec les droits de son créateur, et
 *     ses propres affectations ne sont jamais consultées (revue FI-04).
 *   - Définition (agent seulement) : `PATCH /identities/{id}`. Le contrat n'a pas de `PATCH` pour
 *     une Application.
 */
type TokenView = {
  id: string;
  name?: string | undefined;
  description?: string | undefined;
  created?: string | undefined;
  owner?: string | undefined;
};

export function TokenDetailPage({
  tenantId,
  kind,
  tokenId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  kind: TokenKind;
  tokenId: string;
  tab: TokenTab;
  onTabChange: (tab: TokenTab) => void;
}) {
  const { t, i18n } = useTranslation();
  const identity = useQuery({ ...identityQuery(tenantId, tokenId), enabled: kind === 'agent' });
  const application = useQuery({ ...applicationQuery(tenantId, tokenId), enabled: kind === 'api' });
  const members = useQuery({ ...membersQuery(tenantId), enabled: kind === 'api' });
  const query = kind === 'agent' ? identity : application;
  const data: (ContractIdentity & ContractApplication) | undefined = query.data;
  const view: TokenView | undefined = data?.id
    ? {
        id: data.id,
        name: data.name,
        description: data.description,
        created: data.created,
        owner: data.user_id,
      }
    : undefined;
  const ownerName = (() => {
    const owner = (members.data ?? []).find((member) => member.id === view?.owner);
    if (!owner) return view?.owner;
    return [owner.firstname, owner.lastname].filter(Boolean).join(' ') || owner.username || owner.id;
  })();
  const name = view?.name ?? tokenId;

  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('access.tokens.detail.tabs.summary'),
      content: () => <SummaryTab tenantId={tenantId} kind={kind} view={view} ownerName={ownerName} />,
    },
    ...(kind === 'agent'
      ? [
          {
            id: 'rights',
            label: t('access.tokens.detail.tabs.rights'),
            content: () => <RightsTab tenantId={tenantId} clientId={tokenId} />,
          },
          {
            id: 'definition',
            label: t('access.tokens.detail.tabs.definition'),
            permission: '/identity/edit',
            resource: { type: 'identity', id: tokenId },
            content: () => (data ? <DefinitionTab tenantId={tenantId} identity={data} /> : null),
          },
        ]
      : []),
  ];

  return (
    <ResourceDetailPage
      title={name}
      description={t('access.tokens.detail.subtitle', {
        kind: t(`access.tokens.kinds.${kind}`),
        when: view?.created ? formatRelative(new Date(view.created), new Date(), i18n.language) : '—',
      })}
      status={
        kind === 'agent' ? (
          <AgentBadge client="mcp" />
        ) : (
          <Badge variant="secondary">{t('access.tokens.kinds.api')}</Badge>
        )
      }
      backTo={accessHref.tokens(tenantId)}
      state={{ isPending: query.isPending, error: query.error, found: !query.isSuccess || Boolean(view) }}
      tabs={tabs}
      activeTab={kind === 'api' && tab !== 'summary' ? 'summary' : tab}
      onTabChange={(next) =>
        onTabChange((['summary', 'rights', 'definition'] as const).find((id) => id === next) ?? 'summary')
      }
      actions={
        <DeleteAction
          label={t('access.tokens.detail.delete')}
          confirm={t('access.tokens.detail.confirmDelete', { name })}
          deleted={t('access.tokens.detail.deleted', { name })}
          // Jeton API : depuis 62363998, son PROPRIÉTAIRE le supprime, ou qui porte
          // `/application/delete`. La console ne liste que les jetons de l'utilisateur : le bouton
          // reste ouvert, et un refus (403) est dit par `DeleteAction`.
          {...(kind === 'agent'
            ? { permission: '/identity/delete', resource: { type: 'identity', id: tokenId } }
            : {})}
          remove={() => (kind === 'agent' ? deleteIdentity(tokenId) : deleteApplication(tokenId))}
          invalidate={[
            queryKeys.identities(tenantId),
            accessKeys.applications(tenantId),
            queryKeys.assignments(tenantId),
          ]}
          backTo={accessHref.tokens(tenantId)}
          testId="token-delete"
        />
      }
      testId="token-detail"
    />
  );
}

function SummaryTab({
  tenantId,
  kind,
  view,
  ownerName,
}: {
  tenantId: string;
  kind: TokenKind;
  view: TokenView | undefined;
  ownerName: string | undefined;
}) {
  const { t, i18n } = useTranslation();
  const session = useSession();
  const env = runtimeEnv();
  if (!view) return null;
  return (
    <div className="space-y-8">
      <DefinitionList testId="token-summary">
        <DefinitionRow label={t('access.tokens.reveal.clientId')}>
          <CopyValue value={view.id} label={t('access.tokens.reveal.clientId')} />
        </DefinitionRow>
        <DefinitionRow label={t('access.tokens.fields.kind')}>
          <Badge variant={kind === 'agent' ? 'info' : 'secondary'}>{t(`access.tokens.kinds.${kind}`)}</Badge>
        </DefinitionRow>
        <DefinitionRow label={t('access.common.description')}>
          <span className="text-muted-foreground">{view.description ?? '—'}</span>
        </DefinitionRow>
        <DefinitionRow label={t('access.common.created')}>
          <span className="text-muted-foreground">
            {view.created ? formatRelative(new Date(view.created), new Date(), i18n.language) : '—'}
          </span>
        </DefinitionRow>
        {kind === 'api' && (
          <DefinitionRow label={t('access.tokens.detail.owner')}>
            <span className="text-muted-foreground">{ownerName ?? '—'}</span>
          </DefinitionRow>
        )}
        <DefinitionRow label={t('access.tokens.reveal.secret')}>
          <span className="text-muted-foreground" data-testid="token-secret-sealed">
            {t('access.common.neverShown')}
          </span>
        </DefinitionRow>
      </DefinitionList>

      <p className="max-w-2xl text-control text-muted-foreground">
        {kind === 'agent' ? t('access.tokens.kindHelp.agent') : t('access.tokens.kindHelp.api')}{' '}
        {t('access.tokens.detail.secretNote')}
      </p>

      <section className="space-y-3">
        <h3 className="text-sm font-medium text-foreground">{t('access.tokens.connect.title')}</h3>
        <ConnectSteps
          tenantId={tenantId}
          clientId={view.id}
          tokenUrl={tokenEndpoint(env.oidcBaseUrl, session?.realm ?? tenantId)}
          mcpUrl={env.mcpUrl}
        />
      </section>
    </div>
  );
}

/** Droits d'un jeton d'agent, et l'octroi d'un rôle sur un projet (`principal_type = client`). */
function RightsTab({ tenantId, clientId }: { tenantId: string; clientId: string }) {
  const { t } = useTranslation();
  const [granting, setGranting] = useState(false);
  return (
    <div className="space-y-6">
      {granting && (
        <section className="space-y-3 rounded-xl border bg-surface-1 p-4" data-testid="token-grant">
          <h3 className="text-sm font-medium text-foreground">{t('access.tokens.detail.grantTitle')}</h3>
          <ProjectGrantForm tenantId={tenantId} clientId={clientId} onDone={() => setGranting(false)} />
        </section>
      )}
      <PrincipalRights
        tenantId={tenantId}
        principalId={clientId}
        description={t('access.tokens.detail.rightsHint')}
        secondaryActions={
          granting ? undefined : (
            <Button
              variant="outline"
              size="sm"
              onClick={() => setGranting(true)}
              data-testid="token-grant-open"
            >
              <ShieldPlusIcon />
              {t('access.tokens.detail.grant')}
            </Button>
          )
        }
        testId="token-rights"
      />
    </div>
  );
}

function ProjectGrantForm({
  tenantId,
  clientId,
  onDone,
}: {
  tenantId: string;
  clientId: string;
  onDone: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const projects = useQuery(projectsQuery(tenantId));
  const roles = useQuery(rolesQuery(tenantId));
  const grant = useMutation({
    mutationFn: (values: FormValues) => {
      const assignment = toTokenGrant({ ...values, kind: 'agent' }, clientId);
      if (!assignment) throw new Error('assignment');
      return createAssignment(assignment);
    },
    onSuccess: async () => {
      toast.success(t('access.grant.granted'));
      await queryClient.invalidateQueries({ queryKey: queryKeys.assignments(tenantId) });
      onDone();
    },
  });
  return (
    <ResourceForm
      mode="create"
      schema={tokenRightsSchema}
      fields={tokenRightsFields(
        t,
        (projects.data?.items ?? []).flatMap((project) =>
          project.id ? [{ value: project.id, label: project.name ?? project.id }] : [],
        ),
        (roles.data ?? []).flatMap((role) =>
          role.id ? [{ value: role.id, label: role.name ?? role.id }] : [],
        ),
      )}
      initialValues={{ kind: 'agent', projectId: '', roleId: '' }}
      onCreate={(payload) => grant.mutateAsync(payload as FormValues)}
      submitLabel={t('access.grant.submit')}
      onCancel={onDone}
      testId="token-grant-form"
    />
  );
}

function DefinitionTab({ tenantId, identity }: { tenantId: string; identity: ContractIdentity }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const save = useMutation({
    mutationFn: (operations: Parameters<typeof patchIdentity>[1]) =>
      patchIdentity(identity.id ?? '', operations),
    onSuccess: async () => {
      toast.success(t('access.common.saved'));
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: accessKeys.identity(tenantId, identity.id ?? '') }),
        queryClient.invalidateQueries({ queryKey: queryKeys.identities(tenantId) }),
      ]);
    },
  });
  return (
    <div className="max-w-3xl">
      <ResourceForm
        mode="edit"
        original={identity}
        schema={tokenEditSchema}
        fields={tokenIdentityFields(t)}
        initialValues={{ name: identity.name ?? '', description: identity.description ?? '' }}
        toPayload={(values) => toTokenEditPayload(identity as Record<string, unknown>, values)}
        onPatch={(operations) => save.mutateAsync(operations)}
        testId="token-definition"
      />
    </div>
  );
}
