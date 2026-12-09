// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { toJsonPatch } from '@graal/api';
import {
  ArrowRightIcon,
  CheckIcon,
  ChevronRightIcon,
  CircleCheckIcon,
  CopyIcon,
  CpuIcon,
  DownloadIcon,
  GlobeIcon,
  Loader2Icon,
  PlusIcon,
  RotateCcwIcon,
  ShieldCheckIcon,
  TimerIcon,
  Trash2Icon,
  TriangleAlertIcon,
} from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { usePlatformAdmin } from '@/auth/use-platform-admin';
import {
  Can,
  errorDetail,
  PageHeader,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  type DetailTab,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { CodeBlock } from '@/components/ui/code-block';
import { Switch } from '@/components/ui/switch';
import { ToggleGroup, ToggleGroupItem } from '@/components/ui/toggle-group';
import { DeleteAction } from '@/features/access/delete-action';
import { ResourceAccess } from '@/features/access/assignment-lists';
import { DefinitionList, DefinitionRow, LabelChips } from '@/features/data/definition';
import { ConfirmDialog } from '@/features/security/confirm-dialog';
import { saveBlob } from '@/lib/download';
import { runtimeEnv } from '@/lib/env';
import { formatRelative } from '@/lib/format';
import { cn } from '@/lib/utils';
import { adminHref } from '../admin-href';
import { DEVICE_TABS, type DeviceTab } from '../shared/tabs';
import {
  createEnrollment,
  deleteDevice,
  deleteEnrollment,
  deviceKeys,
  deviceMode,
  devicePresence,
  deviceQuery,
  devicesQuery,
  DEVICES_PAGE_SIZE,
  enrollmentsQuery,
  listDevices,
  patchDevice,
  type ContractDevice,
  type ContractEnrollment,
  type DevicePresence,
  type EnrollmentInput,
  type OnlineFilter,
} from './device-api';
import {
  deviceEditSchema,
  deviceFields,
  deviceValuesOf,
  edgeSiteDefaults,
  edgeSiteFields,
  edgeSiteSchema,
  enrollmentDefaults,
  enrollmentFields,
  enrollmentSchema,
  toDeviceEditPayload,
  toEdgeSitePayload,
  toEnrollmentPayload,
} from './device-forms';
import { arrivedDevice, installHost, issuedSite, type IssuedEdgeSite } from './edge-site';

/** Enrôler : geste d'administration (le backend ne vérifie que le quota `ENROLLMENTS_MAX`). */
const adminGuard = (tenantId: string) => ({
  permission: '/tenant/admin',
  resource: { type: 'tenant', id: tenantId },
});

/** Relecture de la liste pendant l'attente d'un site : la présence arrive en moins de 60 s (ADR 0085). */
export const ARRIVAL_POLL_MS = 3_000;
/** Relecture de la fiche d'un appareil en mode agent : sa présence change sans geste de la console. */
const PRESENCE_POLL_MS = 15_000;

function Relative({ value }: { value: string | undefined }) {
  const { i18n } = useTranslation();
  return (
    <span className="text-muted-foreground">
      {value ? formatRelative(new Date(value), new Date(), i18n.language) : '—'}
    </span>
  );
}

const PRESENCE_VARIANT = { online: 'success', offline: 'secondary', untracked: 'outline' } as const;
const PRESENCE_DOT: Record<DevicePresence, string> = {
  online: 'bg-success',
  offline: 'bg-muted-foreground',
  untracked: 'border border-muted-foreground bg-transparent',
};

/** Pastille de présence : point ET libellé (la couleur n'est jamais seule, WCAG 1.4.1). */
export function DevicePresenceBadge({ device }: { device: ContractDevice }) {
  const { t } = useTranslation();
  const presence = devicePresence(device);
  return (
    <Badge variant={PRESENCE_VARIANT[presence]} data-testid="device-presence" data-presence={presence}>
      <span className={cn('size-1.5 shrink-0 rounded-full', PRESENCE_DOT[presence])} aria-hidden />
      {t(`admin.devices.presence.${presence}`)}
    </Badge>
  );
}

const PRESENCE_FILTERS = ['all', 'online', 'offline'] as const;
type PresenceFilter = (typeof PRESENCE_FILTERS)[number];
const toFilter = (online: OnlineFilter): PresenceFilter =>
  online === true ? 'online' : online === false ? 'offline' : 'all';
const fromFilter = (value: string): OnlineFilter =>
  value === 'online' ? true : value === 'offline' ? false : undefined;

/**
 * Appareils en périphérie (lot L5, ADR 0085) — postes sources, passerelles de mesure : des boîtiers
 * k3s rattachés au tenant, qui exécutent des jobs au plus près des capteurs. Pagination du contrat
 * (`page`/`size`), filtre de présence serveur (`online`, dans l'URL). Un appareil n'est jamais créé
 * d'ici : il s'enrôle lui-même (voir `device-api.ts`).
 */
export function DevicesPage({
  tenantId,
  page,
  online,
  onPageChange,
  onOnlineChange,
}: {
  tenantId: string;
  page: number;
  online: OnlineFilter;
  onPageChange: (page: number) => void;
  onOnlineChange: (online: OnlineFilter) => void;
}) {
  const { t } = useTranslation();
  const devices = useQuery(devicesQuery(tenantId, page, online));
  const columns: ListColumn<ContractDevice>[] = [
    {
      id: 'presence',
      header: t('admin.devices.columns.presence'),
      className: 'whitespace-nowrap',
      sortValue: (device) => devicePresence(device),
      cell: (device) => <DevicePresenceBadge device={device} />,
    },
    {
      id: 'name',
      header: t('admin.devices.columns.name'),
      sortValue: (device) => device.name ?? '',
      cell: (device) => (
        <span className="inline-flex items-center gap-2">
          <CpuIcon className="size-3.5 shrink-0 text-muted-foreground" aria-hidden />
          <span className="font-mono text-xs text-foreground">{device.name ?? device.id}</span>
        </span>
      ),
    },
    {
      id: 'location',
      header: t('admin.devices.columns.location'),
      sortValue: (device) => device.location ?? '',
      cell: (device) => (
        <span className="text-muted-foreground">
          {[device.location, device.country].filter(Boolean).join(' · ') || '—'}
        </span>
      ),
    },
    {
      id: 'mode',
      header: t('admin.devices.columns.mode'),
      sortValue: (device) => deviceMode(device),
      cell: (device) => (
        <span className="text-muted-foreground">{t(`admin.devices.modes.${deviceMode(device)}`)}</span>
      ),
    },
    {
      id: 'agent',
      header: t('admin.devices.columns.agent'),
      cell: (device) => (
        <span className="font-mono text-xs text-muted-foreground">{device.agent_version ?? '—'}</span>
      ),
    },
    {
      id: 'lastSeen',
      header: t('admin.devices.columns.lastSeen'),
      align: 'end',
      className: 'whitespace-nowrap',
      sortValue: (device) => device.last_seen ?? '',
      cell: (device) => <Relative value={device.last_seen} />,
    },
  ];
  return (
    <ResourceListPage<ContractDevice>
      title={t('admin.devices.title')}
      description={t('admin.devices.subtitle')}
      state={{ isPending: devices.isPending, error: devices.error, data: devices.data }}
      columns={columns}
      rowKey={(device) => device.id ?? ''}
      rowHref={(device) => (device.id ? adminHref.device(tenantId, device.id) : undefined)}
      search={{
        placeholder: t('admin.devices.searchPlaceholder'),
        text: (device) => `${device.name ?? ''} ${device.location ?? ''} ${device.description ?? ''}`,
      }}
      serverFilters={
        <ToggleGroup
          type="single"
          size="sm"
          variant="outline"
          value={toFilter(online)}
          onValueChange={(next) => next && onOnlineChange(fromFilter(next))}
          aria-label={t('admin.devices.filters.label')}
          data-testid="devices-filter-presence"
        >
          {PRESENCE_FILTERS.map((value) => (
            <ToggleGroupItem key={value} value={value} data-testid={`devices-filter-${value}`}>
              {t(`admin.devices.filters.${value}`)}
            </ToggleGroupItem>
          ))}
        </ToggleGroup>
      }
      pagination={{ mode: 'server', page, size: DEVICES_PAGE_SIZE, onPageChange }}
      primaryAction={{
        label: t('admin.devices.edge.action'),
        icon: PlusIcon,
        to: adminHref.enrollDevice(tenantId),
        ...adminGuard(tenantId),
      }}
      empty={{ title: t('admin.devices.empty.title'), description: t('admin.devices.empty.description') }}
      testId="devices-list"
    />
  );
}

/**
 * L'ORIGINE de l'API de cette console (même origine, ADR 0006), sans `/api/v1` : c'est ce que
 * l'agent de l'appareil attend dans `GRAAL_API` (il signe le chemin complet, ADR 0027).
 */
const apiOrigin = () => new URL(runtimeEnv().apiUrl, window.location.origin).origin;

/**
 * `device_certificate` est le magasin PKCS#12 lui-même (alias `device`, mot de passe vide), encodé en
 * base64 par l'API (`X509CertificateSerializer`) — pas un PEM. Le téléchargement rend le binaire,
 * celui que l'agent lit dans `GRAAL_DEVICE_P12`.
 */
const pkcs12Bytes = (base64: string): Uint8Array<ArrayBuffer> => {
  const binary = atob(base64.replace(/\s+/gu, ''));
  const bytes = new Uint8Array(new ArrayBuffer(binary.length));
  for (let index = 0; index < binary.length; index += 1) bytes[index] = binary.charCodeAt(index);
  return bytes;
};

/** Le certificat émis (mode kubeconfig), affiché une fois après l'enrôlement : à copier ou télécharger. */
function IssuedCertificate({ enrollment }: { enrollment: ContractEnrollment }) {
  const { t } = useTranslation();
  const certificate = enrollment.device_certificate ?? '';
  return (
    <section className="space-y-3 rounded-xl border bg-surface-1 p-4" data-testid="enrollment-certificate">
      <h3 className="text-sm font-medium text-foreground">{t('admin.devices.enroll.issued')}</h3>
      <p className="text-control text-muted-foreground">{t('admin.devices.enroll.issuedHint')}</p>
      <CodeBlock code={certificate} copyable={false} className="text-2xs" />
      <div className="flex flex-wrap gap-2">
        {/* Le magasin est déjà affiché au-dessus : un bouton seul, pas `CopyValue` qui le répéterait à plat. */}
        <Button
          variant="outline"
          size="sm"
          onClick={() =>
            void navigator.clipboard.writeText(certificate).then(
              () => toast.success(t('access.common.copied')),
              () => toast.error(t('access.common.copyFailed')),
            )
          }
          data-testid="enrollment-copy"
        >
          <CopyIcon />
          {t('admin.devices.enroll.copy')}
        </Button>
        <Button
          variant="outline"
          size="sm"
          onClick={() =>
            saveBlob(
              new Blob([pkcs12Bytes(certificate)], { type: 'application/x-pkcs12' }),
              `graal-${enrollment.id ?? 'appareil'}.p12`,
            )
          }
          data-testid="enrollment-download"
        >
          <DownloadIcon />
          {t('admin.devices.enroll.download')}
        </Button>
      </div>
      <p className="text-control text-muted-foreground">{t('admin.devices.enroll.command')}</p>
      <CodeBlock
        code={`GRAAL_API=${apiOrigin()} GRAAL_DEVICE_P12=./graal-${enrollment.id ?? 'appareil'}.p12 graal-device-agent.sh enroll`}
        className="text-2xs"
        data-testid="enrollment-command"
      />
    </section>
  );
}

/**
 * La commande d'installation, en gros, avec son code. Rendue UNE fois par `POST /enrollments` : elle
 * vit dans l'état local de l'écran (ni URL, ni cache de requêtes, ni stockage), et quitter l'écran la
 * perd — même règle que le secret d'un jeton (`token-reveal.tsx`), qui ne masque rien après la copie.
 */
function EdgeInstallCommand({ site }: { site: IssuedEdgeSite }) {
  const { t, i18n } = useTranslation();
  const [copied, setCopied] = useState(false);
  const command = site.installCommand;
  const expires = new Intl.DateTimeFormat(i18n.language, { dateStyle: 'medium', timeStyle: 'short' }).format(
    site.expiresAt,
  );
  const copy = async () => {
    if (!command) return;
    try {
      await navigator.clipboard.writeText(command);
      setCopied(true);
      toast.success(t('admin.devices.edge.copied'));
    } catch {
      toast.error(t('access.common.copyFailed'));
    }
  };
  return (
    <section className="space-y-4" aria-labelledby="edge-install-title" data-testid="edge-install">
      <h2 id="edge-install-title" className="text-base font-medium text-foreground">
        {t('admin.devices.edge.commandTitle')}
      </h2>
      {command ? (
        <div className="space-y-3 rounded-xl border border-primary/30 bg-surface-1 p-4">
          <code
            className="block font-mono text-sm leading-relaxed break-all text-foreground sm:text-base"
            data-testid="edge-install-command"
          >
            {command}
          </code>
          <Button onClick={() => void copy()} data-testid="edge-install-copy">
            {copied ? <CheckIcon /> : <CopyIcon />}
            {copied ? t('admin.devices.edge.copiedLabel') : t('admin.devices.edge.copy')}
          </Button>
        </div>
      ) : (
        <p
          className="flex items-start gap-2 rounded-lg border border-warning/30 bg-warning-subtle px-3 py-2 text-control text-warning-text"
          role="alert"
          data-testid="edge-install-no-command"
        >
          <TriangleAlertIcon className="mt-0.5 size-4 shrink-0" aria-hidden />
          {t('admin.devices.edge.noCommand', { code: site.code ?? '' })}
        </p>
      )}
      <ul className="grid gap-2 text-control text-muted-foreground sm:grid-cols-2">
        <li className="flex items-start gap-2" data-testid="edge-install-expiry">
          <TimerIcon className="mt-0.5 size-4 shrink-0" aria-hidden />
          <span>
            {t('admin.devices.edge.expiry', { code: site.code ?? '', date: expires })}{' '}
            <span className="text-warning-text">{t('admin.devices.edge.once')}</span>
          </span>
        </li>
        <li className="flex items-start gap-2" data-testid="edge-install-network">
          <GlobeIcon className="mt-0.5 size-4 shrink-0" aria-hidden />
          <span>{t('admin.devices.edge.network', { host: installHost(command, apiOrigin()) })}</span>
        </li>
      </ul>
    </section>
  );
}

/** Le site émis et la première liste vue : ce que l'écran garde en mémoire, le temps d'un ajout. */
type Issued = {
  site: IssuedEdgeSite;
  enrollment: ContractEnrollment;
  known: ReadonlySet<string> | undefined;
};

/**
 * La commande, puis l'attente du site : `GET /devices?online=true` relu toutes les 3 s jusqu'à voir
 * un device EN LIGNE créé après l'enrôlement (`arrivedDevice`). La relecture s'arrête à l'arrivée ou
 * à l'échéance du code. Arrivé, le code est consommé : la commande disparaît, « Voir le site » reste.
 */
function EdgeSiteFlow({ tenantId, issued }: { tenantId: string; issued: Issued }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const { site, known } = issued;
  const arrivals = useQuery({
    queryKey: deviceKeys.arrivals(tenantId),
    queryFn: async ({ signal }) => {
      const page = await listDevices({ page: 0, size: 200, online: true }, signal);
      const device = arrivedDevice(page.items, site.since, known);
      if (device) void queryClient.invalidateQueries({ queryKey: [tenantId, 'devices'] });
      // L'échéance se constate à la lecture (jamais au rendu) : la dernière relecture la dit.
      return { device, expired: !device && Date.now() > site.expiresAt.getTime() };
    },
    refetchInterval: (query) =>
      query.state.data?.device || query.state.data?.expired ? false : ARRIVAL_POLL_MS,
    gcTime: 0,
  });
  const device = arrivals.data?.device;
  if (device) {
    return (
      <section
        className="flex flex-wrap items-center gap-3 rounded-xl border border-success/30 bg-success-subtle px-4 py-3"
        role="status"
        data-testid="edge-arrived"
      >
        <CircleCheckIcon className="size-5 shrink-0 text-success-text" aria-hidden />
        <div className="min-w-0 flex-1 space-y-0.5">
          <p className="text-sm font-medium text-success-text">
            {t('admin.devices.edge.arrived', { name: device.name ?? device.id ?? '' })}
          </p>
          <p className="text-2xs text-muted-foreground">{t('admin.devices.edge.arrivedHint')}</p>
        </div>
        <Button
          onClick={() => void navigate({ to: adminHref.device(tenantId, device.id ?? '') })}
          data-testid="edge-view-site"
        >
          {t('admin.devices.edge.view')}
          <ArrowRightIcon />
        </Button>
      </section>
    );
  }
  const expired = arrivals.data?.expired === true;
  return (
    <>
      <EdgeInstallCommand site={site} />
      <section
        className="flex items-start gap-3 rounded-xl border bg-surface-1 px-4 py-3"
        role="status"
        aria-live="polite"
        data-testid="edge-waiting"
        data-expired={expired}
      >
        {expired ? (
          <TriangleAlertIcon className="mt-0.5 size-4 shrink-0 text-warning-text" aria-hidden />
        ) : (
          <Loader2Icon
            className="mt-0.5 size-4 shrink-0 text-info-text motion-safe:animate-spin"
            aria-hidden
          />
        )}
        <div className="space-y-0.5">
          <p className="text-control font-medium text-foreground">
            {expired ? t('admin.devices.edge.expired') : t('admin.devices.edge.waiting', { name: site.name })}
          </p>
          <p className="text-2xs text-muted-foreground">{t('admin.devices.edge.waitingHint')}</p>
          {arrivals.error ? (
            <p className="text-2xs text-danger-text" data-testid="edge-waiting-error">
              {errorDetail(arrivals.error) ?? t('security.common.unknownDetail')}
            </p>
          ) : null}
        </div>
      </section>
    </>
  );
}

/**
 * Ajouter un site edge (ADR 0085, « Le parcours ») : nom et lieu → `POST /enrollments` → la commande
 * à coller, son code (24 h) et la seule exigence réseau → l'attente du site en ligne → « Voir le site ».
 * L'ancien parcours (magasin PKCS#12 de l'ADR 0027) reste là, replié : « mode kubeconfig ». Les
 * enrôlements en attente, communs aux deux modes, sont listés dessous.
 */
export function DeviceEnrollPage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const navigate = useNavigate();
  const enrollments = useQuery(enrollmentsQuery(tenantId));
  const [issued, setIssued] = useState<Issued | undefined>();
  const [generation, setGeneration] = useState(0);
  const [kubeconfigOpen, setKubeconfigOpen] = useState(false);
  const [certificate, setCertificate] = useState<ContractEnrollment | undefined>();
  const [certificateGeneration, setCertificateGeneration] = useState(0);
  const [removing, setRemoving] = useState<ContractEnrollment | undefined>();
  // `gcTime: 0` : la réponse porte le code et la commande, elle ne survit pas dans le cache des mutations.
  const createSite = useMutation({
    mutationFn: async (payload: EnrollmentInput) => {
      // La liste d'avant : un device qui y figure n'est pas le nouveau site (garde, voir `arrivedDevice`).
      const known = await listDevices({ page: 0, size: 200 })
        .then((page) => new Set(page.items.map((device) => device.id ?? '')))
        .catch(() => undefined);
      const enrollment = await createEnrollment(payload);
      return { enrollment, known };
    },
    gcTime: 0,
    onSuccess: async ({ enrollment, known }, payload) => {
      const site = issuedSite(enrollment, payload.description ?? '', new Date());
      queryClient.removeQueries({ queryKey: deviceKeys.arrivals(tenantId) });
      setIssued({ site, enrollment, known });
      // Mode agent coupé (pas de code) : le magasin PKCS#12 de la même réponse sert de repli.
      if (!site.code) setKubeconfigOpen(true);
      toast.success(t(site.code ? 'admin.devices.edge.created' : 'admin.devices.enroll.created'));
      await queryClient.invalidateQueries({ queryKey: deviceKeys.enrollments(tenantId) });
    },
  });
  const createCertificate = useMutation({
    mutationFn: (payload: { description: string }) => createEnrollment(payload),
    gcTime: 0,
    onSuccess: async (enrollment) => {
      toast.success(t('admin.devices.enroll.created'));
      setCertificate(enrollment);
      setCertificateGeneration((current) => current + 1);
      await queryClient.invalidateQueries({ queryKey: deviceKeys.enrollments(tenantId) });
    },
  });
  const remove = useMutation({
    mutationFn: (enrollment: ContractEnrollment) => deleteEnrollment(enrollment.id ?? ''),
    onSuccess: async () => {
      toast.success(t('admin.devices.enroll.revoked'));
      await queryClient.invalidateQueries({ queryKey: deviceKeys.enrollments(tenantId) });
    },
    onError: (error) => toast.error(errorDetail(error) ?? t('security.common.unknownDetail')),
  });
  const columns: ListColumn<ContractEnrollment>[] = [
    {
      id: 'description',
      header: t('admin.devices.enroll.columns.description'),
      cell: (enrollment) => <span className="text-foreground">{enrollment.description || '—'}</span>,
    },
    {
      id: 'id',
      header: t('admin.common.identifier'),
      cell: (enrollment) => <span className="font-mono text-2xs text-muted-foreground">{enrollment.id}</span>,
    },
    {
      id: 'created',
      header: t('admin.common.created'),
      align: 'end',
      sortValue: (enrollment) => enrollment.created ?? '',
      cell: (enrollment) => <Relative value={enrollment.created} />,
    },
  ];
  const restart = () => {
    setIssued(undefined);
    setGeneration((current) => current + 1);
    queryClient.removeQueries({ queryKey: deviceKeys.arrivals(tenantId) });
  };
  return (
    <div className="space-y-2" data-testid="device-enroll-page">
      <div className="mx-auto max-w-3xl space-y-6 px-6 pt-5">
        <PageHeader title={t('admin.devices.edge.title')} description={t('admin.devices.edge.subtitle')} />
        {issued ? (
          <div className="space-y-5" data-testid="edge-site">
            {issued.site.code ? (
              <EdgeSiteFlow tenantId={tenantId} issued={issued} />
            ) : (
              <>
                <p
                  className="flex items-start gap-2 rounded-lg border border-warning/30 bg-warning-subtle px-3 py-2 text-control text-warning-text"
                  role="alert"
                  data-testid="edge-agent-off"
                >
                  <TriangleAlertIcon className="mt-0.5 size-4 shrink-0" aria-hidden />
                  {t('admin.devices.edge.agentOff')}
                </p>
                {issued.enrollment.device_certificate && <IssuedCertificate enrollment={issued.enrollment} />}
              </>
            )}
            <Button variant="ghost" size="sm" onClick={restart} data-testid="edge-restart">
              <RotateCcwIcon />
              {t('admin.devices.edge.another')}
            </Button>
          </div>
        ) : (
          <ResourceForm
            key={generation}
            mode="create"
            schema={edgeSiteSchema}
            fields={edgeSiteFields(t)}
            initialValues={edgeSiteDefaults()}
            toPayload={toEdgeSitePayload}
            onCreate={(payload) => createSite.mutateAsync(payload as EnrollmentInput)}
            onCancel={() => void navigate({ to: adminHref.devices(tenantId) })}
            submitLabel={t('admin.devices.edge.submit')}
            permission={adminGuard(tenantId)}
            testId="edge-site-form"
          />
        )}
        <details
          className="group rounded-xl border bg-surface-1"
          open={kubeconfigOpen}
          onToggle={(event) => setKubeconfigOpen(event.currentTarget.open)}
          data-testid="enrollment-kubeconfig"
        >
          <summary
            className="flex cursor-pointer list-none items-center gap-2 rounded-xl px-4 py-3 text-control text-foreground outline-none select-none focus-visible:ring-3 focus-visible:ring-ring/50 [&::-webkit-details-marker]:hidden"
            data-testid="enrollment-kubeconfig-toggle"
          >
            <ChevronRightIcon
              className="size-4 shrink-0 text-muted-foreground transition-transform group-open:rotate-90"
              aria-hidden
            />
            <span className="font-medium">{t('admin.devices.kubeconfig.title')}</span>
            <span className="text-2xs text-muted-foreground">{t('admin.devices.kubeconfig.hint')}</span>
          </summary>
          <div className="space-y-4 border-t p-4">
            <p className="text-control text-muted-foreground">{t('admin.devices.enroll.subtitle')}</p>
            <ResourceForm
              key={certificateGeneration}
              mode="create"
              schema={enrollmentSchema}
              fields={enrollmentFields(t)}
              initialValues={enrollmentDefaults()}
              toPayload={toEnrollmentPayload}
              onCreate={(payload) => createCertificate.mutateAsync(payload as { description: string })}
              submitLabel={t('admin.devices.enroll.submit')}
              permission={adminGuard(tenantId)}
              testId="enrollment-form"
            />
            {certificate && <IssuedCertificate enrollment={certificate} />}
          </div>
        </details>
      </div>
      <ResourceListPage<ContractEnrollment>
        title={t('admin.devices.enroll.pending')}
        description={t('admin.devices.enroll.pendingHint')}
        state={{ isPending: enrollments.isPending, error: enrollments.error, data: enrollments.data }}
        columns={columns}
        rowKey={(enrollment) => enrollment.id ?? ''}
        rowActions={(enrollment) => (
          <Can {...adminGuard(tenantId)} mode="disable">
            <Button
              variant="ghost"
              size="icon-sm"
              aria-label={t('admin.devices.enroll.revoke')}
              onClick={() => setRemoving(enrollment)}
              data-testid={`enrollment-revoke-${enrollment.id ?? ''}`}
            >
              <Trash2Icon />
            </Button>
          </Can>
        )}
        defaultSort={{ columnId: 'created', direction: 'desc' }}
        pagination={{ mode: 'client', size: 20 }}
        empty={{ title: t('admin.devices.enroll.none') }}
        testId="enrollments-list"
      />
      <ConfirmDialog
        open={removing !== undefined}
        onOpenChange={(open) => {
          if (!open) setRemoving(undefined);
        }}
        title={t('admin.devices.enroll.revoke')}
        description={t('admin.devices.enroll.confirmRevoke', {
          name: removing?.description ?? removing?.id ?? '',
        })}
        confirmLabel={t('admin.devices.enroll.revoke')}
        pending={remove.isPending}
        onConfirm={() => {
          if (removing) remove.mutate(removing, { onSettled: () => setRemoving(undefined) });
        }}
        testId="enrollment-revoke-confirm"
      />
    </div>
  );
}

/**
 * « Fiable » (`trusted`) : l'appareil peut recevoir l'identité des jobs qu'il exécute (ADR 0025,
 * « cluster externe » ; ADR 0027 M9). Réservé à l'administrateur de la PLATEFORME (`usePlatformAdmin`,
 * même garde que les gestes réservés de la facturation) ET au droit `/device/edit`, que
 * `DeviceManager#updateDevice` exige aussi ; le backend refuse de toute façon (403). Passer à
 * « fiable » se confirme, le retirer non. JSON Patch du seul champ (`toJsonPatch`).
 */
export function DeviceTrust({ tenantId, device }: { tenantId: string; device: ContractDevice }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const { isPlatformAdmin } = usePlatformAdmin();
  const [confirming, setConfirming] = useState(false);
  const trusted = device.trusted === true;
  const deviceId = device.id ?? '';
  const save = useMutation({
    mutationFn: (next: boolean) => patchDevice(deviceId, toJsonPatch(device, { ...device, trusted: next })),
    onSuccess: async (_saved, next) => {
      toast.success(t(next ? 'admin.devices.trust.granted' : 'admin.devices.trust.revoked'));
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: deviceKeys.device(tenantId, deviceId) }),
        queryClient.invalidateQueries({ queryKey: [tenantId, 'devices'] }),
      ]);
    },
    onError: (error) =>
      toast.error(
        t('admin.devices.trust.failed', { detail: errorDetail(error) ?? t('security.common.unknownDetail') }),
      ),
  });
  return (
    <section
      className="max-w-3xl space-y-2 rounded-xl border bg-surface-1 px-4 py-3"
      data-testid="device-trust"
    >
      <div className="flex items-start gap-3">
        <ShieldCheckIcon className="mt-0.5 size-4 shrink-0 text-muted-foreground" aria-hidden />
        <div className="min-w-0 flex-1 space-y-1">
          {isPlatformAdmin ? (
            <label htmlFor="device-trusted" className="text-control font-medium text-foreground">
              {t('admin.devices.trust.label')}
            </label>
          ) : (
            <p className="text-control font-medium text-foreground">{t('admin.devices.trust.label')}</p>
          )}
          <p className="text-2xs text-muted-foreground" id="device-trusted-help">
            {t('admin.devices.trust.help')}
          </p>
          {deviceMode(device) === 'agent' && (
            <p className="text-2xs text-muted-foreground">{t('admin.devices.trust.agentNote')}</p>
          )}
          {!isPlatformAdmin && (
            <p className="text-2xs text-muted-foreground" data-testid="device-trust-readonly">
              {t(trusted ? 'admin.devices.trust.isTrusted' : 'admin.devices.trust.isNotTrusted')}{' '}
              {t('admin.devices.trust.reserved')}
            </p>
          )}
        </div>
        {isPlatformAdmin && (
          <Can permission="/device/edit" resource={{ type: 'device', id: deviceId }} mode="disable">
            <Switch
              id="device-trusted"
              checked={trusted}
              disabled={save.isPending}
              aria-describedby="device-trusted-help"
              onCheckedChange={(next) => (next ? setConfirming(true) : save.mutate(false))}
              data-testid="device-trusted"
            />
          </Can>
        )}
      </div>
      <ConfirmDialog
        open={confirming}
        onOpenChange={setConfirming}
        title={t('admin.devices.trust.confirmTitle', { name: device.name ?? deviceId })}
        description={t('admin.devices.trust.confirm')}
        confirmLabel={t('admin.devices.trust.confirmLabel')}
        pending={save.isPending}
        onConfirm={() => save.mutate(true, { onSettled: () => setConfirming(false) })}
        testId="device-trust-confirm"
      />
    </section>
  );
}

export function DeviceDetailPage({
  tenantId,
  deviceId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  deviceId: string;
  tab: DeviceTab;
  onTabChange: (tab: DeviceTab) => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const device = useQuery({
    ...deviceQuery(tenantId, deviceId),
    refetchInterval: (query) =>
      query.state.data && deviceMode(query.state.data) === 'agent' ? PRESENCE_POLL_MS : false,
  });
  const name = device.data?.name ?? deviceId;
  const resource = { type: 'device', id: deviceId };
  const save = useMutation({
    mutationFn: (operations: Parameters<typeof patchDevice>[1]) => patchDevice(deviceId, operations),
    onSuccess: async () => {
      toast.success(t('admin.common.saved'));
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: deviceKeys.device(tenantId, deviceId) }),
        queryClient.invalidateQueries({ queryKey: [tenantId, 'devices'] }),
      ]);
    },
  });
  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('admin.devices.detail.tabs.summary'),
      content: () =>
        device.data ? (
          <div className="space-y-5">
            <DefinitionList testId="device-summary">
              <DefinitionRow label={t('admin.devices.columns.presence')}>
                <DevicePresenceBadge device={device.data} />
              </DefinitionRow>
              <DefinitionRow label={t('admin.devices.columns.lastSeen')}>
                <span data-testid="device-last-seen">
                  <Relative value={device.data.last_seen} />
                </span>
              </DefinitionRow>
              <DefinitionRow label={t('admin.devices.columns.mode')}>
                <span data-testid="device-mode">{t(`admin.devices.modes.${deviceMode(device.data)}`)}</span>
              </DefinitionRow>
              <DefinitionRow label={t('admin.devices.columns.agent')}>
                <span className="font-mono text-xs" data-testid="device-agent-version">
                  {device.data.agent_version ?? '—'}
                </span>
              </DefinitionRow>
              <DefinitionRow label={t('admin.devices.columns.location')}>
                {[device.data.location, device.data.country].filter(Boolean).join(' · ') || '—'}
              </DefinitionRow>
              <DefinitionRow label={t('admin.devices.columns.target')}>
                <span className="font-mono text-xs">
                  {[device.data.target?.type, device.data.target?.subtype, device.data.target?.mode]
                    .filter(Boolean)
                    .join(' · ') || '—'}
                </span>
              </DefinitionRow>
              <DefinitionRow label={t('admin.devices.fields.instanceTypes')}>
                <span className="font-mono text-xs">
                  {(device.data.allowed_instance_types ?? []).join(', ') || '—'}
                </span>
              </DefinitionRow>
              <DefinitionRow label={t('admin.common.labels')}>
                <LabelChips labels={device.data.labels} />
              </DefinitionRow>
              <DefinitionRow label={t('admin.common.description')}>
                <span className="text-muted-foreground">{device.data.description ?? '—'}</span>
              </DefinitionRow>
              <DefinitionRow label={t('admin.common.created')}>
                <Relative value={device.data.created} />
              </DefinitionRow>
            </DefinitionList>
            <DeviceTrust tenantId={tenantId} device={device.data} />
          </div>
        ) : null,
    },
    {
      id: 'definition',
      label: t('admin.devices.detail.tabs.definition'),
      permission: '/device/edit',
      resource,
      content: () =>
        device.data ? (
          <div className="max-w-3xl">
            <ResourceForm
              mode="edit"
              original={device.data}
              schema={deviceEditSchema(t)}
              fields={deviceFields(t)}
              initialValues={deviceValuesOf(device.data)}
              toPayload={(values) => toDeviceEditPayload(device.data as Record<string, unknown>, values)}
              onPatch={(operations) => save.mutateAsync(operations)}
              testId="device-definition"
            />
          </div>
        ) : null,
    },
    {
      id: 'access',
      label: t('admin.devices.detail.tabs.access'),
      content: () => (
        <ResourceAccess
          tenantId={tenantId}
          resource={resource}
          title={t('admin.common.accessTitle')}
          empty={{ title: t('admin.common.accessEmpty') }}
          testId="device-access"
        />
      ),
    },
  ];
  return (
    <ResourceDetailPage
      title={<span className="font-mono">{name}</span>}
      description={device.data?.description ?? ''}
      status={device.data ? <DevicePresenceBadge device={device.data} /> : undefined}
      backTo={adminHref.devices(tenantId)}
      backLabel={t('admin.devices.title')}
      state={{
        isPending: device.isPending,
        error: device.error,
        found: !device.isSuccess || Boolean(device.data?.id),
      }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(DEVICE_TABS.parse(next))}
      actions={
        <DeleteAction
          label={t('admin.devices.detail.delete')}
          confirm={t('admin.devices.detail.confirmDelete', { name })}
          deleted={t('admin.devices.detail.deleted', { name })}
          permission="/device/delete"
          resource={resource}
          remove={() => deleteDevice(deviceId)}
          invalidate={[[tenantId, 'devices']]}
          backTo={adminHref.devices(tenantId)}
          testId="device-delete"
        />
      }
      testId="device-detail"
    />
  );
}
