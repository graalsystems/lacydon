// SPDX-License-Identifier: Apache-2.0
import {
  BrainCircuitIcon,
  CodeXmlIcon,
  CpuIcon,
  HardDriveIcon,
  PlugIcon,
  RadioTowerIcon,
  ServerIcon,
  type LucideIcon,
} from 'lucide-react';
import { useId, type CSSProperties } from 'react';
import starburstUrl from '@/assets/tech/starburst.png';
import { cn } from '@/lib/utils';
import { TECH_LOGOS, type TechId, type TechLogoData } from './tech-icons.data';

/**
 * Icône d'une charge de travail par sa TECHNOLOGIE — le seul endroit qui dit quel logo montre un type de job,
 * un moteur d'entrepôt, un moteur de flux, un espace de travail, un endpoint, une connexion, une infrastructure
 * ou un bucket.
 *
 * Écart shadcn assumé (`components/ui` = primitives) : composant maison, sans équivalent dans le registre
 * shadcn ; posé ici parce qu'il est partagé par toutes les aires.
 *
 * - **Mêmes logos que la console legacy** (2026-11-01, demande de Vincent) : chaque entrée de WORKLOAD_TECHS
 *   reprend l'icône Iconify que le legacy affichait pour ce type (`runtime-icon`, `endpoint-icon`, `infra-icon`,
 *   `bucket-icon` et les formulaires `*-new` de `platform/application/ui`), tracés embarqués au build
 *   (`tech-icons.data.ts`, `scripts/gen-tech-icons.mjs`) — jamais de CDN. Starburst : l'image du legacy.
 * - **Couleurs** : les logos à palette (SVG Logos, vscode-icons) gardent leurs couleurs de marque, comme dans le
 *   legacy — la règle « couleurs uniquement via tokens » vaut pour l'interface, pas pour l'œuvre d'un tiers. Les
 *   monochromes sont en `currentColor` (token de l'appelant). En sombre, un logo à palette est posé sur une
 *   pastille claire (`bg-foreground`) : AWS, MySQL ont des tracés presque noirs. Le logo Starburst (blanc et
 *   sarcelle) a l'inverse : pastille sombre en clair.
 * - Sans logo (SQL, XGBoost en job, SQL Server, bucket géré…) : l'icône lucide de l'appelant (`fallback`), sinon
 *   celle de la famille.
 * - Décoratives (`aria-hidden`) : le nom du type est toujours écrit à côté.
 */
export type WorkloadKind =
  'job' | 'warehouse' | 'stream' | 'workspace' | 'endpoint' | 'connection' | 'infrastructure' | 'bucket';

/** Un logo : une icône embarquée, ou l'image Starburst du legacy (marque de Starburst Data, Inc.). */
export type WorkloadLogo = TechId | 'starburst';

export const WORKLOAD_TECHS = {
  // runtime-icon.component.html et job-new.component.html du legacy.
  job: {
    python: 'bx:bxl-python',
    bash: 'codicon:terminal-bash',
    spark: 'cib:apache-spark',
    lowcode: 'ic:outline-code-off',
    dbt: 'simple-icons:dbt',
    hive: 'simple-icons:apachehive',
    'database-migration': 'eos-icons:database-migration',
    apachesqoop: 'simple-icons:apachehadoop',
    knime: 'file-icons:knime',
    sas: 'file-icons:sas',
    dask: 'simple-icons:dask',
    flink: 'cib:apache-flink',
    beam: 'cib:apache',
    pulsar: 'simple-icons:apachepulsar',
    apachehadoop: 'simple-icons:apachehadoop',
    apachemapreduce: 'simple-icons:apachehadoop',
    tensorflow: 'cib:tensorflow',
    pytorch: 'cib:pytorch',
    mxnet: 'bx:bxl-python',
    docker: 'simple-icons:docker',
    'spring-batch': 'cib:spring',
    'spring-cloud-data-flow': 'cib:spring',
    'akka-data-pipeline': 'file-icons:akka',
    // Sans icône dans le legacy (ray, xgboost n'en avaient pas ; airflow, notebook, sql n'existaient pas).
    ray: 'simple-icons:ray',
    airflow: 'simple-icons:apacheairflow',
    notebook: 'cib:jupyter',
    // ADR 0110 : pipeline dlt tiré d'un dépôt git — pictogramme carbon (le logo dltHub est un logotype illisible à 16 px).
    dlt: 'carbon:data-refinery',
  },
  // `options.type` d'un entrepôt : datawarehouse-new.component.html et runtime-icon du legacy.
  warehouse: {
    trino: 'simple-icons:trino',
    postgresql: 'logos:postgresql',
    mysql: 'logos:mysql',
    mariadb: 'logos:mariadb-icon',
    oracle: 'logos:oracle',
    db2: 'carbon:ibm-db2-alt',
    snowflake: 'logos:snowflake-icon',
    // Moteurs du legacy que la console ne crée pas : un entrepôt existant garde son logo.
    starburst: 'starburst',
    clickhouse: 'simple-icons:clickhouse',
    druid: 'simple-icons:apachedruid',
    doris: 'cib:apache',
    mongodb: 'simple-icons:mongodb',
    cassandra: 'simple-icons:apachecassandra',
    redis: 'cib:redis',
    influxdb: 'simple-icons:influxdb',
    synapse: 'logos:microsoft-azure',
  },
  // stream-new.component.html ; seuls kafka et pulsar se créent aujourd'hui.
  stream: {
    kafka: 'simple-icons:apachekafka',
    pulsar: 'simple-icons:apachepulsar',
    emqx: 'simple-icons:mqtt',
    rabbitmq: 'simple-icons:rabbitmq',
    debezium: 'icon-park-outline:change',
    sqs: 'logos:aws-sqs',
    eventhub: 'mdi:microsoft-azure',
  },
  workspace: {
    jupyter: 'cib:jupyter',
    vscode: 'vscode-icons:file-type-vscode',
    rstudio: 'simple-icons:rstudioide',
    grafana: 'simple-icons:grafana',
    superset: 'cib:apache',
    metabase: 'simple-icons:metabase',
    zeppelin: 'cib:apache',
    'sas-studio': 'file-icons:sas',
  },
  // endpoint-icon.component.html (`tensorflow`/`pytorch` du legacy = `tfserving`/`torchserve` du contrat).
  endpoint: {
    mlflow: 'simple-icons:mlflow',
    sklearn: 'simple-icons:scikitlearn',
    xgboost: 'file-icons:test-generic',
    lightgbm: 'file-icons:test-generic',
    tfserving: 'cib:tensorflow',
    torchserve: 'cib:pytorch',
  },
  // Bases : celles des entrepôts ; fichiers : choix « Storage type » de bucket-new / endpoint-new.
  connection: {
    postgresql: 'logos:postgresql',
    mysql: 'logos:mysql',
    mariadb: 'logos:mariadb-icon',
    oracle: 'logos:oracle',
    s3: 'logos:aws',
    sftp: 'arcticons:ftpclient',
    http: 'ic:baseline-http',
    hdfs: 'simple-icons:apachehadoop',
  },
  // infra-icon.component.html (`Infrastructure.type`), plus le `target.subtype` des clusters gérés.
  infrastructure: {
    aws: 'logos:aws',
    azure: 'logos:microsoft-azure',
    gcp: 'logos:google-cloud',
    scaleway: 'simple-icons:scaleway',
    ovh: 'simple-icons:ovh',
    hetzner: 'simple-icons:hetzner',
    eks: 'logos:aws',
    aks: 'logos:microsoft-azure',
    gke: 'logos:google-cloud',
  },
  // bucket-icon.component.html. `managed` n'a PAS le logo AWS du legacy : le stockage géré de graal n'est pas AWS.
  bucket: {
    s3: 'mdi:aws',
    azure: 'logos:microsoft-azure',
    gcp: 'logos:google-cloud',
  },
} as const satisfies Record<WorkloadKind, Record<string, WorkloadLogo>>;

const FAMILY_FALLBACK: Record<WorkloadKind, LucideIcon | TechId> = {
  job: CpuIcon,
  // L'icône « Data Warehouses » de la navigation legacy.
  warehouse: 'maki:warehouse',
  stream: RadioTowerIcon,
  workspace: CodeXmlIcon,
  endpoint: BrainCircuitIcon,
  connection: PlugIcon,
  infrastructure: ServerIcon,
  bucket: HardDriveIcon,
};

/** Le logo d'une charge, ou `undefined` si la technologie n'en a pas. Pur, testé. */
export function workloadTech(kind: WorkloadKind, type: string | undefined): WorkloadLogo | undefined {
  if (!type) return undefined;
  const techs: Partial<Record<string, WorkloadLogo>> = WORKLOAD_TECHS[kind];
  return techs[type.toLowerCase()];
}

/** Pastille sous un logo à palette en sombre (tracés sombres), et sous Starburst en clair (tracés blancs). */
const CHIP_IN_DARK = 'dark:rounded-xs dark:bg-foreground dark:p-px';
const CHIP_IN_LIGHT = 'rounded-xs bg-foreground p-px dark:bg-transparent dark:p-0';

/** Rend unique, par instance, chaque identifiant interne (dégradé, masque) d'un corps SVG. */
function scopeIds(body: string, ids: readonly string[] | undefined, prefix: string): string {
  if (!ids) return body;
  return ids.reduce(
    (scoped, id) =>
      scoped
        .replaceAll(`id="${id}"`, `id="${prefix}${id}"`)
        .replaceAll(`#${id})`, `#${prefix}${id})`)
        .replaceAll(`"#${id}"`, `"#${prefix}${id}"`),
    body,
  );
}

/**
 * Un logo de technologie, à la hauteur fixée par `className` (`size-*`) ; un logo non carré garde ses
 * proportions (largeur automatique), comme `iconify-inline` dans le legacy.
 */
export function TechLogo({ tech, className }: { tech: WorkloadLogo; className?: string }) {
  const prefix = `tl${useId().replace(/[^\w-]/gu, '')}-`;
  if (tech === 'starburst') {
    return (
      <img
        src={starburstUrl}
        alt=""
        aria-hidden
        data-slot="tech-logo"
        data-tech={tech}
        className={cn('size-4 shrink-0 object-contain', className, CHIP_IN_LIGHT)}
        style={{ width: 'auto', aspectRatio: '57 / 48' }}
      />
    );
  }
  const logo: TechLogoData = TECH_LOGOS[tech];
  const style: CSSProperties | undefined =
    logo.width === logo.height ? undefined : { width: 'auto', aspectRatio: `${logo.width} / ${logo.height}` };
  return (
    <svg
      viewBox={`0 0 ${logo.width} ${logo.height}`}
      aria-hidden
      focusable="false"
      data-slot="tech-logo"
      data-tech={tech}
      data-palette={logo.palette || undefined}
      className={cn('size-4 shrink-0', className, logo.palette && CHIP_IN_DARK)}
      style={style}
      // Corps SVG figé au build depuis les jeux Iconify (`tech-icons.data.ts`), jamais une donnée d'utilisateur.
      dangerouslySetInnerHTML={{ __html: scopeIds(logo.body, logo.ids, prefix) }}
    />
  );
}

export function WorkloadIcon({
  kind,
  type,
  fallback,
  className,
}: {
  kind: WorkloadKind;
  /** Le type tel que le contrat le porte (`python`, `postgresql`, `kafka`…) ; inconnu → repli. */
  type: string | undefined;
  /** Icône lucide quand la technologie n'a pas de logo (défaut : celle de la famille). */
  fallback?: LucideIcon | undefined;
  className?: string;
}) {
  const tech = workloadTech(kind, type);
  if (tech) return <TechLogo tech={tech} className={className} />;
  const family = FAMILY_FALLBACK[kind];
  if (!fallback && typeof family === 'string') return <TechLogo tech={family} className={className} />;
  const Fallback = fallback ?? (family as LucideIcon);
  return <Fallback className={cn('size-4 shrink-0', className)} aria-hidden data-slot="tech-fallback" />;
}
