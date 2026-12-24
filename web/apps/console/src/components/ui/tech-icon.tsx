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
 * Icon of a workload by its TECHNOLOGY — the only place that says which logo a job type,
 * a warehouse engine, a stream engine, a workspace, an endpoint, a connection, an infrastructure
 * or a bucket shows.
 *
 * Accepted shadcn deviation (`components/ui` = primitives): in-house component, without equivalent in the shadcn
 * registry; placed here because it is shared by all areas.
 *
 * - **Same logos as the legacy console** (2026-11-01, Vincent's request): each entry of WORKLOAD_TECHS
 *   takes up the Iconify icon the legacy displayed for this type (`runtime-icon`, `endpoint-icon`, `infra-icon`,
 *   `bucket-icon` and the `*-new` forms of `platform/application/ui`), paths embedded at build time
 *   (`tech-icons.data.ts`, `scripts/gen-tech-icons.mjs`) — never a CDN. Starburst: the legacy image.
 * - **Colors**: palette logos (SVG Logos, vscode-icons) keep their brand colors, as in the
 *   legacy — the rule "colors only through tokens" applies to the interface, not to a third party's work. The
 *   monochrome ones are in `currentColor` (the caller's token). In dark mode, a palette logo is placed on a
 *   light chip (`bg-foreground`): AWS and MySQL have almost black paths. The Starburst logo (white and
 *   teal) has the opposite: dark chip in light mode.
 * - Without a logo (SQL, XGBoost as a job, SQL Server, managed bucket…): the caller's lucide icon (`fallback`),
 *   otherwise that of the family.
 * - Decorative (`aria-hidden`): the type name is always written next to it.
 */
export type WorkloadKind =
  'job' | 'warehouse' | 'stream' | 'workspace' | 'endpoint' | 'connection' | 'infrastructure' | 'bucket';

/** A logo: an embedded icon, or the legacy Starburst image (trademark of Starburst Data, Inc.). */
export type WorkloadLogo = TechId | 'starburst';

export const WORKLOAD_TECHS = {
  // legacy runtime-icon.component.html and job-new.component.html.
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
    // Without an icon in the legacy (ray, xgboost had none; airflow, notebook, sql did not exist).
    ray: 'simple-icons:ray',
    airflow: 'simple-icons:apacheairflow',
    notebook: 'cib:jupyter',
    // ADR 0110: dlt pipeline from a git repository — carbon pictogram (the dltHub logotype is unreadable at 16 px).
    dlt: 'carbon:data-refinery',
  },
  // `options.type` of a warehouse: legacy datawarehouse-new.component.html and runtime-icon.
  warehouse: {
    trino: 'simple-icons:trino',
    postgresql: 'logos:postgresql',
    mysql: 'logos:mysql',
    mariadb: 'logos:mariadb-icon',
    oracle: 'logos:oracle',
    db2: 'carbon:ibm-db2-alt',
    snowflake: 'logos:snowflake-icon',
    // Legacy engines the console does not create: an existing warehouse keeps its logo.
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
  // stream-new.component.html; only kafka and pulsar can be created today.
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
  // endpoint-icon.component.html (legacy `tensorflow`/`pytorch` = contract `tfserving`/`torchserve`).
  endpoint: {
    mlflow: 'simple-icons:mlflow',
    sklearn: 'simple-icons:scikitlearn',
    xgboost: 'file-icons:test-generic',
    lightgbm: 'file-icons:test-generic',
    tfserving: 'cib:tensorflow',
    torchserve: 'cib:pytorch',
  },
  // Databases: those of the warehouses; files: "Storage type" choices of bucket-new / endpoint-new.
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
  // infra-icon.component.html (`Infrastructure.type`), plus the `target.subtype` of managed clusters.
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
  // bucket-icon.component.html. `managed` does NOT have the legacy AWS logo: graal's managed storage is not AWS.
  bucket: {
    s3: 'mdi:aws',
    azure: 'logos:microsoft-azure',
    gcp: 'logos:google-cloud',
  },
} as const satisfies Record<WorkloadKind, Record<string, WorkloadLogo>>;

const FAMILY_FALLBACK: Record<WorkloadKind, LucideIcon | TechId> = {
  job: CpuIcon,
  // The "Data Warehouses" icon of the legacy navigation.
  warehouse: 'maki:warehouse',
  stream: RadioTowerIcon,
  workspace: CodeXmlIcon,
  endpoint: BrainCircuitIcon,
  connection: PlugIcon,
  infrastructure: ServerIcon,
  bucket: HardDriveIcon,
};

/** The logo of a workload, or `undefined` if the technology has none. Pure, tested. */
export function workloadTech(kind: WorkloadKind, type: string | undefined): WorkloadLogo | undefined {
  if (!type) return undefined;
  const techs: Partial<Record<string, WorkloadLogo>> = WORKLOAD_TECHS[kind];
  return techs[type.toLowerCase()];
}

/** Chip under a palette logo in dark mode (dark paths), and under Starburst in light mode (white paths). */
const CHIP_IN_DARK = 'dark:rounded-xs dark:bg-foreground dark:p-px';
const CHIP_IN_LIGHT = 'rounded-xs bg-foreground p-px dark:bg-transparent dark:p-0';

/** Makes each internal identifier (gradient, mask) of an SVG body unique per instance. */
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
 * A technology logo, at the height set by `className` (`size-*`); a non-square logo keeps its
 * proportions (automatic width), like `iconify-inline` in the legacy.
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
      // SVG body frozen at build time from the Iconify sets (`tech-icons.data.ts`), never user data.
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
  /** The type as the contract carries it (`python`, `postgresql`, `kafka`…); unknown → fallback. */
  type: string | undefined;
  /** Lucide icon when the technology has no logo (default: that of the family). */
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
