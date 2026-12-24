// SPDX-License-Identifier: Apache-2.0
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { InfoIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { createAssignment } from '@/api/contract';
import { projectsQuery, queryKeys, rolesQuery } from '@/api/queries';
import {
  errorDetail,
  PageHeader,
  ResourceState,
  usePermission,
  Wizard,
  type FormApi,
  type WizardStep,
} from '@/components/patterns';
import { accessHref, accessKeys, createApplication, createIdentity, type TokenKind } from '../access-api';
import {
  tokenDefaults,
  tokenIdentityFields,
  tokenIdentitySchema,
  tokenKindFields,
  tokenKindOf,
  tokenKindSchemaFor,
  tokenKindsFor,
  tokenRightsFields,
  tokenRightsSchema,
  toTokenGrant,
  toTokenPayload,
} from '../access-forms';
import { TokenReveal, type RevealedToken } from './token-reveal';

/**
 * New token — `Wizard`: Type → Identity → Permissions → Summary, then the ONE-TIME display
 * screen of the secret (`TokenReveal`).
 *
 * An agent token is born without permissions: the wizard requires a project and a role and grants them right after
 * creation (`POST /assignments`, `principal_type = client`). If this grant fails, the token exists
 * anyway — its secret is displayed, and so is the failure: losing the secret because the role failed
 * would force recreating the token.
 *
 * The secret only transits through the local state of this screen: `onSubmit` does not RETURN it (the
 * `Wizard` would otherwise keep its response in the mutation cache).
 *
 * Who can enter: ANY user. The personal API token is subject to no permission
 * (`ApplicationManager#createApplication`); only the agent token, which creates a tenant identity,
 * requires `/identity/create`. So the wizard is not guarded as a whole: without this permission, it only
 * offers the API token and says why (`tokenKindsFor`).
 */
export function TokenWizardPage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const projects = useQuery(projectsQuery(tenantId));
  const roles = useQuery(rolesQuery(tenantId));
  const [revealed, setRevealed] = useState<RevealedToken | undefined>();
  const agentAccess = usePermission('/identity/create', { type: 'tenant', id: tenantId });
  const kinds = tokenKindsFor(agentAccess.allowed);
  const kindSchema = tokenKindSchemaFor(kinds);

  const projectOptions = (projects.data?.items ?? []).flatMap((project) =>
    project.id ? [{ value: project.id, label: project.name ?? project.id }] : [],
  );
  const roleOptions = (roles.data ?? []).flatMap((role) =>
    role.id ? [{ value: role.id, label: role.name ?? role.id }] : [],
  );
  const labelOf = (options: { value: string; label: string }[], value: unknown) =>
    options.find((option) => option.value === value)?.label ?? String(value ?? '');

  const steps: WizardStep[] = [
    {
      id: 'kind',
      label: t('access.tokens.wizard.steps.kind'),
      schema: kindSchema,
      fields: tokenKindFields(t, kinds),
      render: (form: FormApi) => <KindHelp kind={tokenKindOf(form.values)} kinds={kinds} />,
    },
    {
      id: 'identity',
      label: t('access.tokens.wizard.steps.identity'),
      schema: tokenIdentitySchema,
      fields: tokenIdentityFields(t),
    },
    {
      id: 'rights',
      label: t('access.tokens.wizard.steps.rights'),
      schema: tokenRightsSchema,
      fields: tokenRightsFields(t, projectOptions, roleOptions),
      render: (form: FormApi) =>
        tokenKindOf(form.values) === 'api' ? <KindHelp kind="api" /> : <KindHelp kind="agent" rights />,
    },
    {
      id: 'review',
      label: t('access.tokens.wizard.steps.review'),
      schema: kindSchema,
      render: (form: FormApi) => {
        const kind = tokenKindOf(form.values);
        return (
          <dl className="grid gap-x-8 gap-y-3 text-control sm:grid-cols-2" data-testid="token-review">
            <Review label={t('access.tokens.fields.kind')} value={t(`access.tokens.kinds.${kind}`)} />
            <Review label={t('access.tokens.fields.name')} value={String(form.values['name'] ?? '')} />
            {kind === 'agent' && (
              <>
                <Review
                  label={t('access.tokens.fields.project')}
                  value={labelOf(projectOptions, form.values['projectId'])}
                />
                <Review
                  label={t('access.tokens.fields.role')}
                  value={labelOf(roleOptions, form.values['roleId'])}
                />
              </>
            )}
          </dl>
        );
      },
    },
  ];

  if (revealed) {
    return (
      <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
        <PageHeader
          title={t('access.tokens.reveal.heading')}
          description={t('access.tokens.reveal.subtitle')}
        />
        <TokenReveal tenantId={tenantId} token={revealed} />
      </div>
    );
  }

  // The initial values of the `Wizard` are taken at its mount: we wait for the verdict, otherwise
  // the agent would be preselected for someone who is not entitled to it.
  if (agentAccess.pending) return <ResourceState kind="loading" />;

  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('access.tokens.wizard.title')} description={t('access.tokens.wizard.subtitle')} />
      <Wizard
        steps={steps}
        initialValues={tokenDefaults(kinds)}
        submitLabel={t('access.tokens.wizard.submit')}
        onCancel={() => void navigate({ to: accessHref.tokens(tenantId) })}
        onSubmit={async (values) => {
          const kind = tokenKindOf(values);
          const payload = toTokenPayload(values);
          const created = kind === 'agent' ? await createIdentity(payload) : await createApplication(payload);
          let grant: RevealedToken['grant'];
          const assignment = toTokenGrant(values, created.clientId);
          if (assignment) {
            try {
              await createAssignment(assignment);
              grant = {
                status: 'granted',
                role: labelOf(roleOptions, values['roleId']),
                project: labelOf(projectOptions, values['projectId']),
              };
            } catch (error) {
              grant = { status: 'failed', detail: errorDetail(error) ?? t('security.common.unknownDetail') };
            }
          }
          await Promise.all([
            queryClient.invalidateQueries({ queryKey: queryKeys.identities(tenantId) }),
            queryClient.invalidateQueries({ queryKey: accessKeys.applications(tenantId) }),
            queryClient.invalidateQueries({ queryKey: queryKeys.assignments(tenantId) }),
          ]);
          setRevealed({
            kind,
            name: payload.name,
            clientId: created.clientId,
            secret: created.secret,
            grant,
          });
          return undefined;
        }}
        testId="token-wizard"
      />
    </div>
  );
}

function KindHelp({
  kind,
  rights = false,
  kinds,
}: {
  kind: TokenKind;
  rights?: boolean;
  /** Offered kinds: when the agent is not among them, we say why instead of keeping quiet about it. */
  kinds?: readonly TokenKind[];
}) {
  const { t } = useTranslation();
  const hint =
    'flex items-start gap-2 rounded-lg border bg-surface-1 px-3 py-2 text-control text-muted-foreground';
  return (
    <div className="space-y-2">
      <p className={hint} data-testid={`token-kind-help-${kind}`}>
        <InfoIcon className="mt-0.5 size-4 shrink-0" aria-hidden />
        {rights ? t('access.tokens.wizard.rightsHelp') : t(`access.tokens.kindHelp.${kind}`)}
      </p>
      {kinds && !kinds.includes('agent') && (
        <p className={hint} data-testid="token-agent-reserved">
          <InfoIcon className="mt-0.5 size-4 shrink-0" aria-hidden />
          {t('access.tokens.wizard.agentReserved')}
        </p>
      )}
    </div>
  );
}

function Review({ label, value }: { label: string; value: string }) {
  return (
    <div className="flex items-baseline justify-between gap-4 border-b pb-2">
      <dt className="text-muted-foreground">{label}</dt>
      <dd className="text-right text-foreground">{value}</dd>
    </div>
  );
}
