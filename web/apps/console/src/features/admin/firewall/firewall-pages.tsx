// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { ArrowDownLeftIcon, ArrowUpRightIcon, CircleCheckIcon, CircleXIcon, PlusIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import {
  asPage,
  PageHeader,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  type DetailTab,
  type ListColumn,
} from '@/components/patterns';
import { DeleteAction } from '@/features/access/delete-action';
import { DefinitionList, DefinitionRow } from '@/features/data/definition';
import { formatRelative } from '@/lib/format';
import { adminHref } from '../admin-href';
import { FIREWALL_RULE_TABS, type FirewallRuleTab } from '../shared/tabs';
import { EgressFlows } from './egress-flows';
import {
  checkFirewallAccess,
  createFirewallRule,
  deleteFirewallRule,
  firewallKeys,
  firewallRuleQuery,
  firewallRulesQuery,
  patchFirewallRule,
  type ContractFirewallRule,
  type FirewallRuleInput,
} from './firewall-api';
import {
  firewallDefaults,
  firewallRuleFields,
  firewallRuleSchema,
  firewallValuesOf,
  ipCheckFields,
  ipCheckSchema,
  toFirewallRuleEditPayload,
  toFirewallRulePayload,
} from './firewall-forms';

/**
 * Garde des gestes : `/tenant/admin`, comme le backend (écritures depuis d40545fa, LECTURES depuis
 * ccfeabee). Un membre sans ce droit reçoit 403 dès la lecture : liste et détail rendent l'état
 * « accès refusé » traduit (`ResourceState`), l'administrateur de la plateforme garde sa vue.
 */
const guard = (tenantId: string) => ({
  permission: '/tenant/admin',
  resource: { type: 'tenant', id: tenantId },
});

function Direction({ type }: { type: string | undefined }) {
  const { t } = useTranslation();
  const egress = type === 'egress';
  const Icon = egress ? ArrowUpRightIcon : ArrowDownLeftIcon;
  return (
    <span className="inline-flex items-center gap-1.5 whitespace-nowrap">
      <Icon className="size-3.5 text-muted-foreground" aria-hidden />
      {t(`admin.firewall.types.${egress ? 'egress' : 'ingress'}`)}
    </span>
  );
}

/** Vérifier une adresse (`GET /firewall/rules/check/{ip}`) : réponse « autorisée » ou « refusée ». */
function IpCheck() {
  const { t } = useTranslation();
  const [verdict, setVerdict] = useState<{ ip: string; granted: boolean } | undefined>();
  return (
    <section className="space-y-3 rounded-xl border bg-surface-1 p-4" data-testid="firewall-check">
      <div className="space-y-1">
        <h2 className="text-sm font-medium text-foreground">{t('admin.firewall.check.title')}</h2>
        <p className="text-2xs text-muted-foreground">{t('admin.firewall.check.hint')}</p>
      </div>
      <ResourceForm
        mode="create"
        schema={ipCheckSchema(t)}
        fields={ipCheckFields(t)}
        initialValues={{ ip: '' }}
        onCreate={async (payload) => {
          const ip = String((payload as { ip: string }).ip).trim();
          const status = await checkFirewallAccess(ip);
          setVerdict({ ip, granted: status.granted === true });
        }}
        submitLabel={t('admin.firewall.check.submit')}
        testId="firewall-check-form"
      />
      {verdict && (
        <p
          role="status"
          className="inline-flex items-center gap-2 text-control"
          data-testid="firewall-check-verdict"
          data-granted={verdict.granted ? 'true' : 'false'}
        >
          {verdict.granted ? (
            <CircleCheckIcon className="size-4 text-success" aria-hidden />
          ) : (
            <CircleXIcon className="size-4 text-danger" aria-hidden />
          )}
          {verdict.granted
            ? t('admin.firewall.check.granted', { ip: verdict.ip })
            : t('admin.firewall.check.denied', { ip: verdict.ip })}
        </p>
      )}
    </section>
  );
}

/**
 * Pare-feu — règles du tenant (porting README #20–22). Revue du 27/09 : rien n'APPLIQUE ces règles
 * au trafic aujourd'hui ; l'écran le dit dans son en-tête, et la vérification d'une adresse
 * interroge la même logique que le backend.
 */
export function FirewallPage({ tenantId }: { tenantId: string }) {
  const { t, i18n } = useTranslation();
  const rules = useQuery(firewallRulesQuery(tenantId));
  const now = new Date();
  const columns: ListColumn<ContractFirewallRule>[] = [
    {
      id: 'type',
      header: t('admin.firewall.columns.type'),
      sortValue: (rule) => rule.type ?? '',
      cell: (rule) => <Direction type={rule.type} />,
    },
    {
      id: 'source',
      header: t('admin.firewall.columns.source'),
      sortValue: (rule) => rule.source ?? '',
      cell: (rule) => <span className="font-mono text-xs">{rule.source ?? '—'}</span>,
    },
    {
      id: 'target',
      header: t('admin.firewall.columns.target'),
      sortValue: (rule) => rule.target ?? '',
      cell: (rule) => <span className="font-mono text-xs">{rule.target ?? '—'}</span>,
    },
    {
      id: 'ports',
      header: t('admin.firewall.columns.ports'),
      cell: (rule) => (
        <span className="font-mono text-xs text-muted-foreground">
          {(rule.protocol ?? '').toUpperCase()} {rule.ports ?? ''}
        </span>
      ),
    },
    {
      id: 'description',
      header: t('admin.firewall.columns.description'),
      cell: (rule) => (
        <span className="block max-w-80 truncate text-muted-foreground">{rule.description ?? '—'}</span>
      ),
    },
    {
      id: 'updated',
      header: t('admin.common.updated'),
      align: 'end',
      className: 'whitespace-nowrap',
      sortValue: (rule) => rule.updated ?? '',
      cell: (rule) => (
        <span className="text-muted-foreground">
          {rule.updated ? formatRelative(new Date(rule.updated), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];
  return (
    <div className="space-y-2" data-testid="firewall-page">
      <ResourceListPage<ContractFirewallRule>
        title={t('admin.firewall.title')}
        description={t('admin.firewall.subtitle')}
        state={{ isPending: rules.isPending, error: rules.error, data: asPage(rules.data) }}
        columns={columns}
        rowKey={(rule) => rule.id ?? ''}
        rowHref={(rule) => (rule.id ? adminHref.firewallRule(tenantId, rule.id) : undefined)}
        search={{
          placeholder: t('admin.firewall.searchPlaceholder'),
          text: (rule) =>
            `${rule.source ?? ''} ${rule.target ?? ''} ${rule.ports ?? ''} ${rule.description ?? ''}`,
        }}
        filters={[
          {
            id: 'type',
            label: t('admin.firewall.columns.type'),
            options: (['ingress', 'egress'] as const).map((type) => ({
              value: type,
              label: t(`admin.firewall.types.${type}`),
            })),
            match: (rule, value) => rule.type === value,
          },
        ]}
        defaultSort={{ columnId: 'type', direction: 'desc' }}
        pagination={{ mode: 'client', size: 20 }}
        primaryAction={{
          label: t('admin.firewall.new'),
          icon: PlusIcon,
          to: adminHref.newFirewallRule(tenantId),
          ...guard(tenantId),
        }}
        empty={{ title: t('admin.firewall.empty.title'), description: t('admin.firewall.empty.description') }}
        testId="firewall-list"
      />
      <div className="px-6 pb-6">
        <IpCheck />
      </div>
      <EgressFlows tenantId={tenantId} />
    </div>
  );
}

export function FirewallRuleCreatePage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const create = useMutation({
    mutationFn: (payload: FirewallRuleInput) => createFirewallRule(payload),
    onSuccess: async (rule) => {
      toast.success(t('admin.firewall.created'));
      await queryClient.invalidateQueries({ queryKey: firewallKeys.rules(tenantId) });
      await navigate({
        to: rule.id ? adminHref.firewallRule(tenantId, rule.id) : adminHref.firewall(tenantId),
      });
    },
  });
  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('admin.firewall.newTitle')} description={t('admin.firewall.newSubtitle')} />
      <ResourceForm
        mode="create"
        schema={firewallRuleSchema(t)}
        fields={firewallRuleFields(t)}
        initialValues={firewallDefaults()}
        toPayload={toFirewallRulePayload}
        onCreate={(payload) => create.mutateAsync(payload as FirewallRuleInput)}
        onCancel={() => void navigate({ to: adminHref.firewall(tenantId) })}
        permission={guard(tenantId)}
        testId="firewall-form"
      />
    </div>
  );
}

export function FirewallRuleDetailPage({
  tenantId,
  ruleId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  ruleId: string;
  tab: FirewallRuleTab;
  onTabChange: (tab: FirewallRuleTab) => void;
}) {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const rule = useQuery(firewallRuleQuery(tenantId, ruleId));
  const label = rule.data?.description || ruleId;
  const save = useMutation({
    mutationFn: (operations: Parameters<typeof patchFirewallRule>[1]) =>
      patchFirewallRule(ruleId, operations),
    onSuccess: async () => {
      toast.success(t('admin.common.saved'));
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: firewallKeys.rule(tenantId, ruleId) }),
        queryClient.invalidateQueries({ queryKey: firewallKeys.rules(tenantId) }),
      ]);
    },
  });
  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('admin.firewall.detail.tabs.summary'),
      content: () =>
        rule.data ? (
          <DefinitionList testId="firewall-rule-summary">
            <DefinitionRow label={t('admin.firewall.columns.type')}>
              <Direction type={rule.data.type} />
            </DefinitionRow>
            <DefinitionRow label={t('admin.firewall.fields.protocol')}>
              {(rule.data.protocol ?? '—').toUpperCase()}
            </DefinitionRow>
            <DefinitionRow label={t('admin.firewall.columns.source')}>
              <span className="font-mono text-xs">{rule.data.source ?? '—'}</span>
            </DefinitionRow>
            <DefinitionRow label={t('admin.firewall.columns.target')}>
              <span className="font-mono text-xs">{rule.data.target ?? '—'}</span>
            </DefinitionRow>
            <DefinitionRow label={t('admin.firewall.columns.ports')}>
              <span className="font-mono text-xs">{rule.data.ports ?? '—'}</span>
            </DefinitionRow>
            <DefinitionRow label={t('admin.common.updated')}>
              <span className="text-muted-foreground">
                {rule.data.updated
                  ? formatRelative(new Date(rule.data.updated), new Date(), i18n.language)
                  : '—'}
              </span>
            </DefinitionRow>
          </DefinitionList>
        ) : null,
    },
    {
      id: 'definition',
      label: t('admin.firewall.detail.tabs.definition'),
      ...guard(tenantId),
      content: () =>
        rule.data ? (
          <div className="max-w-3xl">
            <ResourceForm
              mode="edit"
              original={rule.data}
              schema={firewallRuleSchema(t)}
              fields={firewallRuleFields(t)}
              initialValues={firewallValuesOf(rule.data)}
              toPayload={(values) => toFirewallRuleEditPayload(rule.data as Record<string, unknown>, values)}
              onPatch={(operations) => save.mutateAsync(operations)}
              testId="firewall-rule-definition"
            />
          </div>
        ) : null,
    },
  ];
  return (
    <ResourceDetailPage
      title={label}
      description={<span className="font-mono">{ruleId}</span>}
      backTo={adminHref.firewall(tenantId)}
      backLabel={t('admin.firewall.title')}
      state={{
        isPending: rule.isPending,
        error: rule.error,
        found: !rule.isSuccess || Boolean(rule.data?.id),
      }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(FIREWALL_RULE_TABS.parse(next))}
      actions={
        <DeleteAction
          label={t('admin.firewall.detail.delete')}
          confirm={t('admin.firewall.detail.confirmDelete', { name: label })}
          deleted={t('admin.firewall.detail.deleted', { name: label })}
          {...guard(tenantId)}
          remove={() => deleteFirewallRule(ruleId)}
          invalidate={[firewallKeys.rules(tenantId)]}
          backTo={adminHref.firewall(tenantId)}
          testId="firewall-rule-delete"
        />
      }
      testId="firewall-rule-detail"
    />
  );
}
