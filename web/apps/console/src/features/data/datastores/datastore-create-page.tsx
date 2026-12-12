// SPDX-License-Identifier: Apache-2.0
import type { ApiError } from '@graal/api';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import type { TFunction } from 'i18next';
import { InfoIcon } from 'lucide-react';
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { z } from 'zod';
import {
  FormFields,
  PageHeader,
  ResourceState,
  Wizard,
  type FieldErrors,
  type FormApi,
  type WizardStep,
} from '@/components/patterns';
import { ToggleGroup, ToggleGroupItem } from '@/components/ui/toggle-group';
import { projectsQuery } from '@/api/queries';
import {
  infrastructuresFullQuery,
  instanceTypesFullQuery,
} from '@/features/admin/infrastructures/infrastructure-api';
import { instanceTypeField, managedCatalog } from '@/features/data/warehouses/managed-warehouse';
import { cn } from '@/lib/utils';
import {
  createDataStore,
  DATASTORE_ENGINES,
  datastoreEnginesQuery,
  datastoreKeys,
  ECPHORIA_EMBEDDING_PROVIDERS,
  isDataStoreEngine,
  type EcphoriaEmbeddingProvider,
  type ContractDataStoreEngine,
  type DataStoreEngineId,
} from './datastore-api';
import {
  boundsFor,
  chosenIndex,
  datastoreDefaults,
  editionFields,
  editionValue,
  engineOf,
  ecphoriaStepFields,
  engineSchema,
  instanceTypeOf,
  optionsSchema,
  placementFields,
  placementSchema,
  replicationFields,
  replicationSchema,
  resetReplication,
  toDataStorePayload,
  type CreateCatalogs,
} from './datastore-forms';
import { FAMILY_OF, footprint, isSelectable, serverField, unavailability } from './datastore-model';
import { FINGERPRINT_COMMAND, formatPodLabels, toClientKeys, toExternalClients } from './ecphoria-options';
import { EngineIcon, FootprintPanel } from './datastore-ui';

/**
 * Nouveau magasin géré (ADR 0120) : `POST /datastores` sous `/datastore/create` sur le locataire et
 * `/project/edit` sur son projet. Cinq étapes (`Wizard`) :
 *
 *   1. Moteur — parmi `GET /datastore-engines` : un moteur indisponible (désactivé par la plateforme, pas encore
 *      servi par l'installation) reste VISIBLE, grisé, avec son motif ; Neo4j : l'édition (Enterprise seulement
 *      si la politique du locataire l'autorise, c'est-à-dire avec une licence attestée).
 *   2. Options — propres au moteur : Ecphoria (fournisseur de vecteurs, profil lexical, clés clientes par
 *      empreinte SHA-256, clients externes) ; les autres moteurs n'en ont pas.
 *   3. Placement — projet, infrastructure fiable et privée (les écartées nommées avec leur raison), type
 *      d'instance, volume et classe de stockage.
 *   4. Réplication — réplicas et copies, bornés par la politique effective (min, max, valeurs interdites, copies
 *      ≤ réplicas) ; le COÛT (réplicas × type d'instance) s'affiche avant la création.
 *   5. Récapitulatif.
 *
 * Refus du serveur : `DATASTORE_INVALID` nomme le champ (erreur sur le champ + texte dans le bandeau) ; un 501
 * (`datastore.<engine>`, `datastore.neo4j-enterprise`) reste « fonction indisponible », sans rouge.
 */
export function DataStoreCreatePage({ tenantId, projectId }: { tenantId: string; projectId?: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const engines = useQuery(datastoreEnginesQuery(tenantId));
  const infrastructures = useQuery(infrastructuresFullQuery(tenantId));
  const instanceTypes = useQuery(instanceTypesFullQuery(tenantId));
  const projects = useQuery(projectsQuery(tenantId));

  const catalogs = useMemo<CreateCatalogs>(
    () => ({
      engines: engines.data ?? [],
      managed: managedCatalog(infrastructures.data, instanceTypes.data),
      instanceTypes: instanceTypes.data ?? [],
      projects: (projects.data?.items ?? [])
        .filter((project): project is typeof project & { id: string } => Boolean(project.id))
        .map((project) => ({ value: project.id, label: project.name ?? project.id })),
    }),
    [engines.data, infrastructures.data, instanceTypes.data, projects.data],
  );
  const initialValues = useMemo(() => datastoreDefaults(catalogs, projectId), [catalogs, projectId]);

  const pending = [engines, infrastructures, instanceTypes, projects].some(
    (query) => query.isPending && !query.error,
  );
  if (pending)
    return (
      <Frame>
        <ResourceState kind="loading" rows={4} />
      </Frame>
    );
  // Sans la politique des moteurs, rien ne se choisit : l'état du pattern (501 compris) le dit.
  if (engines.error)
    return (
      <Frame>
        <ResourceState kind="error" error={engines.error} />
      </Frame>
    );

  const steps: WizardStep[] = [
    {
      id: 'engine',
      label: t('datastores.form.steps.engine'),
      description: t('datastores.form.steps.engineHelp'),
      schema: engineSchema(t, catalogs),
      render: (form) => <EngineStep form={form} catalogs={catalogs} />,
    },
    {
      id: 'options',
      label: t('datastores.form.steps.options'),
      description: t('datastores.form.steps.optionsHelp'),
      schema: optionsSchema(t),
      render: (form) => <OptionsStep form={form} />,
    },
    {
      id: 'placement',
      label: t('datastores.form.steps.placement'),
      description: t('datastores.form.steps.placementHelp'),
      schema: placementSchema(t, catalogs),
      fields: placementFields(t, catalogs),
    },
    {
      id: 'replication',
      label: t('datastores.form.steps.replication'),
      description: t('datastores.form.steps.replicationHelp'),
      schema: replicationSchema(t, catalogs),
      render: (form) => <ReplicationStep form={form} catalogs={catalogs} />,
    },
    {
      id: 'review',
      label: t('datastores.form.steps.review'),
      description: t('datastores.form.steps.reviewHelp'),
      schema: z.object({}),
      render: (form) => <Review form={form} catalogs={catalogs} />,
    },
  ];

  const create = async (values: Record<string, unknown>) => {
    const store = await createDataStore(toDataStorePayload(values, catalogs));
    toast.success(t('datastores.form.created', { name: store.name ?? '' }));
    await queryClient.invalidateQueries({ queryKey: datastoreKeys.all(tenantId) });
    await navigate({
      to: store.id ? `/${tenantId}/datastores/${encodeURIComponent(store.id)}` : `/${tenantId}/datastores`,
    });
  };

  return (
    <Frame>
      <Wizard
        steps={steps}
        initialValues={initialValues}
        onSubmit={create}
        submitLabel={t('datastores.form.create')}
        onCancel={() => void navigate({ to: `/${tenantId}/datastores` })}
        permission={{ permission: '/datastore/create', resource: { type: 'tenant', id: tenantId } }}
        mapServerError={(error) => ({ fields: serverFieldErrors(t, error, catalogs, initialValues) })}
        testId="datastore-wizard"
      />
    </Frame>
  );
}

function Frame({ children }: { children: React.ReactNode }) {
  const { t } = useTranslation();
  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('datastores.form.title')} description={t('datastores.form.subtitle')} />
      {children}
    </div>
  );
}

/** Le champ que nomme un 400 du serveur, avec son texte (le bandeau du `Wizard` le dit aussi). */
function serverFieldErrors(
  t: TFunction,
  error: ApiError,
  catalogs: CreateCatalogs,
  values: Record<string, unknown>,
): FieldErrors {
  if (error.status !== 400) return {};
  const field = serverField(error, instanceTypeField(chosenIndex(catalogs.managed, values)));
  return field ? { [field]: t('datastores.form.errors.server') } : {};
}

function EngineStep({ form, catalogs }: { form: FormApi; catalogs: CreateCatalogs }) {
  const { t } = useTranslation();
  const current = isDataStoreEngine(form.values['engine']) ? form.values['engine'] : '';
  const choose = (engine: string) => {
    if (!isDataStoreEngine(engine)) return;
    const next = { ...form.values, engine, edition: 'community' };
    form.setValue('engine', engine);
    form.setValue('edition', 'community');
    const { replicas, copies } = resetReplication(catalogs, next);
    form.setValue('replicas', replicas);
    form.setValue('copies', copies);
  };
  const error = form.errorFor('engine');
  const neo4j = engineOf(catalogs, 'neo4j');
  return (
    <div className="space-y-4" data-testid="datastore-engine-picker">
      <ToggleGroup
        type="single"
        variant="outline"
        spacing={2}
        value={current}
        onValueChange={choose}
        className="grid w-full grid-cols-1 items-stretch gap-2 sm:grid-cols-2"
        aria-label={t('datastores.form.fields.engine')}
      >
        {DATASTORE_ENGINES.map((engine) => (
          <EngineChoice key={engine} engine={engine} policy={engineOf(catalogs, engine)} />
        ))}
      </ToggleGroup>
      {error && (
        <p className="text-2xs text-danger-text" role="alert" data-testid="datastore-engine-error">
          {error}
        </p>
      )}
      {current === 'neo4j' && (
        <FormFields
          fields={editionFields(t, neo4j)}
          form={{
            ...form,
            setValue: (name, value) => {
              form.setValue(name, value);
              const { replicas, copies } = resetReplication(catalogs, { ...form.values, [name]: value });
              form.setValue('replicas', replicas);
              form.setValue('copies', copies);
            },
          }}
        />
      )}
    </div>
  );
}

/**
 * Les options propres au moteur. Ecphoria : fournisseur de vecteurs et profil lexical (fixés à la création),
 * clés clientes saisies par leur EMPREINTE SHA-256 (la plateforme ne détient jamais le secret d'un client) et
 * clients externes (espace de noms + étiquettes de pods). Les autres moteurs n'ont rien à fixer ici.
 */
function OptionsStep({ form }: { form: FormApi }) {
  const { t } = useTranslation();
  if (form.values['engine'] !== 'ecphoria')
    return (
      <p className="text-control text-muted-foreground" data-testid="datastore-options-none">
        {t('datastores.form.noOptions')}
      </p>
    );
  return (
    <div className="space-y-4" data-testid="datastore-ecphoria-options">
      <p className="flex items-start gap-2 text-2xs text-muted-foreground">
        <InfoIcon className="mt-0.5 size-3.5 shrink-0" aria-hidden />
        {t('datastores.ecphoria.immutableNote')}
      </p>
      <FormFields fields={ecphoriaStepFields(t)} form={form} />
      <p
        className="flex items-start gap-2 text-2xs text-muted-foreground"
        data-testid="ecphoria-fingerprint-help"
      >
        <InfoIcon className="mt-0.5 size-3.5 shrink-0" aria-hidden />
        {t('datastores.ecphoria.fingerprintHelp', { command: FINGERPRINT_COMMAND })}
      </p>
    </div>
  );
}

function EngineChoice({
  engine,
  policy,
}: {
  engine: DataStoreEngineId;
  policy: ContractDataStoreEngine | undefined;
}) {
  const { t } = useTranslation();
  const selectable = isSelectable(policy);
  const why = unavailability(policy) ?? (policy ? undefined : 'notImplemented');
  const family = FAMILY_OF[engine];
  return (
    <ToggleGroupItem
      value={engine}
      disabled={!selectable}
      data-testid={`datastore-engine-${engine}`}
      data-available={selectable}
      className={cn(
        'h-full w-full items-start justify-start gap-2.5 rounded-lg px-3 py-2.5 text-left whitespace-normal',
        'data-[state=on]:border-signal-text data-[state=on]:bg-surface-2',
        'disabled:opacity-60',
      )}
    >
      <EngineIcon engine={engine} className="mt-0.5 size-4 text-muted-foreground" />
      <span className="min-w-0 flex-1 space-y-0.5">
        <span className="flex items-center gap-2">
          <span className="text-control font-medium text-foreground">
            {t(`datastores.engines.${engine}`)}
          </span>
          <span className="text-2xs text-muted-foreground">{t(`datastores.families.${family}`)}</span>
        </span>
        <span className="block text-2xs font-normal text-muted-foreground">
          {t(`datastores.engineHelp.${engine}`)}
        </span>
        {why && (
          <span
            className="block text-2xs font-normal text-warning-text"
            data-testid={`datastore-engine-${engine}-reason`}
          >
            {t(`datastores.unavailable.${why}`, { reason: policy?.unavailable_reason ?? '' })}
          </span>
        )}
      </span>
    </ToggleGroupItem>
  );
}

function ReplicationStep({ form, catalogs }: { form: FormApi; catalogs: CreateCatalogs }) {
  const { t } = useTranslation();
  const bounds = boundsFor(catalogs, form.values);
  const replicas = Number(form.values['replicas']);
  return (
    <div className="space-y-4">
      <FormFields
        fields={replicationFields(t, bounds, replicas)}
        form={{
          ...form,
          setValue: (name, value) => {
            form.setValue(name, value);
            // Moins de réplicas que de copies : les copies redescendent (copies ≤ réplicas).
            if (name === 'replicas' && Number(form.values['copies']) > Number(value))
              form.setValue('copies', String(value));
          },
        }}
      />
      {!bounds.copies && (
        <p
          className="flex items-start gap-2 text-2xs text-muted-foreground"
          data-testid="datastore-no-copies"
        >
          <InfoIcon className="mt-0.5 size-3.5 shrink-0" aria-hidden />
          {t(`datastores.form.noReplication.${String(form.values['engine'])}`, {
            defaultValue: t('datastores.form.noReplication.default'),
          })}
        </p>
      )}
      <Cost form={form} catalogs={catalogs} />
    </div>
  );
}

function Cost({ form, catalogs }: { form: FormApi; catalogs: CreateCatalogs }) {
  const instanceType = instanceTypeOf(catalogs.managed, form.values);
  const type = catalogs.instanceTypes.find((item) => item.id === instanceType);
  const replicas = Number(form.values['replicas']) || 1;
  const storageSize =
    typeof form.values['storageSize'] === 'string' ? form.values['storageSize'] || '10Gi' : '10Gi';
  return (
    <FootprintPanel
      footprint={footprint(type, replicas, storageSize)}
      instanceType={instanceType || '—'}
      storageSize={storageSize}
    />
  );
}

function ecphoriaReviewRows(t: TFunction, values: Record<string, unknown>): [string, string][] {
  const provider = (ECPHORIA_EMBEDDING_PROVIDERS as readonly string[]).includes(
    String(values['ecEmbeddingProvider']),
  )
    ? (values['ecEmbeddingProvider'] as EcphoriaEmbeddingProvider)
    : 'none';
  const keys = toClientKeys(values);
  const clients = toExternalClients(values);
  return [
    [t('datastores.ecphoria.fields.provider'), t(`datastores.ecphoria.providers.${provider}`)],
    [
      t('datastores.ecphoria.fields.lexical'),
      t(
        values['ecLexicalProfile'] === 'multilingual'
          ? 'datastores.ecphoria.lexicalProfiles.multilingual'
          : 'datastores.ecphoria.lexicalProfiles.default',
      ),
    ],
    [
      t('datastores.ecphoria.fields.clientKeys'),
      keys.map((key) => `${key.name} (${t(`datastores.ecphoria.roles.${key.role}`)})`).join(', '),
    ],
    [
      t('datastores.ecphoria.fields.externalClients'),
      clients.map((client) => `${client.namespace} ${formatPodLabels(client.pod_labels)}`).join(' ; '),
    ],
  ];
}

function Review({ form, catalogs }: { form: FormApi; catalogs: CreateCatalogs }) {
  const { t } = useTranslation();
  const values = form.values;
  const engine = String(values['engine'] ?? '');
  const edition = editionValue(values);
  const infrastructure = catalogs.managed.selectable.find((item) => item.id === values['infrastructure']);
  const project = catalogs.projects.find((item) => item.value === values['project']);
  const rows: [string, string][] = [
    [
      t('datastores.form.fields.engine'),
      isDataStoreEngine(engine) ? t(`datastores.engines.${engine}`) : engine,
    ],
    ...(edition
      ? ([[t('datastores.form.fields.edition'), t(`datastores.editions.${edition}`)]] as [string, string][])
      : []),
    [t('datastores.form.fields.name'), String(values['name'] ?? '')],
    [t('datastores.form.fields.project'), project?.label ?? ''],
    [t('datastores.form.fields.infrastructure'), infrastructure?.name ?? ''],
    [t('datastores.form.fields.instanceType'), instanceTypeOf(catalogs.managed, values)],
    [t('datastores.form.fields.storageSize'), String(values['storageSize'] || '10Gi')],
    [t('datastores.form.fields.storageClass'), String(values['storageClass'] ?? '')],
    [t('datastores.form.fields.replicas'), String(values['replicas'] ?? '')],
    [t('datastores.form.fields.copies'), String(values['copies'] ?? '')],
    ...(engine === 'ecphoria' ? ecphoriaReviewRows(t, values) : []),
  ];
  return (
    <div className="space-y-4">
      <dl className="grid gap-x-8 gap-y-2 text-control sm:grid-cols-2" data-testid="datastore-review">
        {rows.map(([label, value]) => (
          <div key={label} className="flex items-baseline justify-between gap-4 border-b pb-2">
            <dt className="text-muted-foreground">{label}</dt>
            <dd className="min-w-0 text-right break-all text-foreground">{value || '—'}</dd>
          </div>
        ))}
      </dl>
      <Cost form={form} catalogs={catalogs} />
    </div>
  );
}
