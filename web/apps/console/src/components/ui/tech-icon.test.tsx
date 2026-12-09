// SPDX-License-Identifier: Apache-2.0
import { render } from '@testing-library/react';
import { WavesIcon } from 'lucide-react';
import { describe, expect, it } from 'vitest';
import { ENDPOINT_TYPES } from '@/features/admin/endpoints/endpoint-api';
import { STREAM_ENGINES } from '@/features/admin/streams/stream-api';
import { WORKSPACE_TYPES } from '@/features/admin/workspaces/workspace-forms';
import { CONNECTION_TYPES } from '@/features/data/connections/connection-api';
import { BUCKET_TYPES } from '@/features/data/buckets/bucket-types';
import { WAREHOUSE_ENGINES } from '@/features/data/warehouses/warehouse-model';
import { JOB_TYPES } from '@/features/jobs/types';
import { ICON_SETS, TECH_LOGOS } from './tech-icons.data';
import { WORKLOAD_TECHS, WorkloadIcon, workloadTech } from './tech-icon';

/**
 * Types connus du legacy que la console ne crée pas (encore) : un objet existant garde son logo.
 * Les fournisseurs d'infrastructure n'ont pas d'énumération côté console (`Infrastructure.type` libre).
 */
const LEGACY_ONLY: Record<keyof typeof WORKLOAD_TECHS, readonly string[]> = {
  job: [],
  warehouse: [
    'starburst',
    'clickhouse',
    'druid',
    'doris',
    'mongodb',
    'cassandra',
    'redis',
    'influxdb',
    'synapse',
  ],
  stream: ['emqx', 'rabbitmq', 'debezium', 'sqs', 'eventhub'],
  workspace: [],
  endpoint: [],
  connection: [],
  infrastructure: ['aws', 'azure', 'gcp', 'scaleway', 'ovh', 'hetzner', 'eks', 'aks', 'gke'],
  bucket: [],
};

describe('icônes des charges par technologie', () => {
  it('chaque clé est un type réel de son aire ou un type du legacy déclaré, et chaque logo est embarqué', () => {
    const known: Record<keyof typeof WORKLOAD_TECHS, readonly string[]> = {
      job: JOB_TYPES,
      warehouse: WAREHOUSE_ENGINES,
      stream: STREAM_ENGINES,
      workspace: WORKSPACE_TYPES,
      endpoint: ENDPOINT_TYPES,
      connection: CONNECTION_TYPES,
      infrastructure: [],
      bucket: BUCKET_TYPES,
    };
    for (const [kind, techs] of Object.entries(WORKLOAD_TECHS)) {
      const area = kind as keyof typeof known;
      for (const [type, tech] of Object.entries(techs)) {
        expect([...known[area], ...LEGACY_ONLY[area]], `${kind}/${type}`).toContain(type);
        if (tech !== 'starburst')
          expect(TECH_LOGOS[tech].body.length, `${kind}/${type} → ${tech}`).toBeGreaterThan(10);
      }
    }
  });

  it('reprend le choix de la console legacy (runtime-icon, endpoint-icon, infra-icon, bucket-icon)', () => {
    expect(workloadTech('job', 'spark')).toBe('cib:apache-spark');
    expect(workloadTech('job', 'python')).toBe('bx:bxl-python');
    expect(workloadTech('job', 'bash')).toBe('codicon:terminal-bash');
    expect(workloadTech('job', 'dbt')).toBe('simple-icons:dbt');
    expect(workloadTech('job', 'sas')).toBe('file-icons:sas');
    expect(workloadTech('job', 'apachesqoop')).toBe('simple-icons:apachehadoop');
    expect(workloadTech('job', 'database-migration')).toBe('eos-icons:database-migration');
    expect(workloadTech('warehouse', 'postgresql')).toBe('logos:postgresql');
    expect(workloadTech('warehouse', 'oracle')).toBe('logos:oracle');
    expect(workloadTech('warehouse', 'db2')).toBe('carbon:ibm-db2-alt');
    expect(workloadTech('warehouse', 'starburst')).toBe('starburst');
    expect(workloadTech('workspace', 'vscode')).toBe('vscode-icons:file-type-vscode');
    expect(workloadTech('workspace', 'superset')).toBe('cib:apache');
    expect(workloadTech('endpoint', 'tfserving')).toBe('cib:tensorflow');
    expect(workloadTech('infrastructure', 'scaleway')).toBe('simple-icons:scaleway');
    expect(workloadTech('bucket', 's3')).toBe('mdi:aws');
    // Écart volontaire : le legacy montrait AWS pour un bucket GÉRÉ, qui n'est pas sur AWS.
    expect(workloadTech('bucket', 'managed')).toBeUndefined();
    expect(workloadTech('job', 'sql')).toBeUndefined();
    expect(workloadTech('job', undefined)).toBeUndefined();
  });

  it('chaque jeu embarqué a sa licence et son auteur (THIRD_PARTY_NOTICES.txt)', () => {
    const used = new Set(Object.values(TECH_LOGOS).map((logo) => logo.set));
    for (const set of used) {
      expect(ICON_SETS[set].license, set).toMatch(
        /^(CC0-1\.0|MIT|ISC|Apache-2\.0|CC-BY-4\.0|CC-BY-SA-4\.0)$/u,
      );
      expect(ICON_SETS[set].author, set).not.toBe('');
    }
  });

  it('monochrome en currentColor ; logo à palette avec pastille en sombre ; repli fourni', () => {
    const { container, rerender } = render(
      <WorkloadIcon kind="job" type="spark" className="text-muted-foreground" />,
    );
    const logo = container.querySelector('svg[data-slot="tech-logo"]');
    expect(logo?.getAttribute('data-tech')).toBe('cib:apache-spark');
    expect(logo?.innerHTML).toContain('currentColor');
    expect(logo?.getAttribute('aria-hidden')).toBe('true');
    expect(logo?.getAttribute('class')).toContain('text-muted-foreground');
    expect(logo?.getAttribute('data-palette')).toBeNull();

    rerender(<WorkloadIcon kind="warehouse" type="mysql" className="size-3.5" />);
    const mysql = container.querySelector('svg[data-slot="tech-logo"]');
    expect(mysql?.getAttribute('data-palette')).toBe('true');
    expect(mysql?.getAttribute('class')).toContain('dark:bg-foreground');
    // Non carré (512 × 349) : hauteur fixée par la classe, largeur proportionnelle.
    expect(mysql?.getAttribute('style')).toContain('width: auto');

    rerender(<WorkloadIcon kind="job" type="sql" fallback={WavesIcon} />);
    expect(container.querySelector('[data-slot="tech-logo"]')).toBeNull();
    expect(container.querySelector('svg[data-slot="tech-fallback"]')?.getAttribute('class')).toContain(
      'lucide-waves',
    );

    // Famille entrepôt : l'icône « Data Warehouses » du legacy (maki:warehouse).
    rerender(<WorkloadIcon kind="warehouse" type="sqlserver" />);
    expect(container.querySelector('[data-slot="tech-logo"]')?.getAttribute('data-tech')).toBe(
      'maki:warehouse',
    );

    rerender(<WorkloadIcon kind="warehouse" type="starburst" />);
    const starburst = container.querySelector('img[data-slot="tech-logo"]');
    expect(starburst?.getAttribute('alt')).toBe('');
    expect(starburst?.getAttribute('class')).toContain('bg-foreground');
  });

  it('rend uniques, par instance, les identifiants internes d’un logo (dégradés)', () => {
    const { container } = render(
      <>
        <WorkloadIcon kind="stream" type="sqs" />
        <WorkloadIcon kind="stream" type="sqs" />
      </>,
    );
    const ids = [...container.querySelectorAll('[id]')].map((node) => node.id);
    expect(ids.length).toBeGreaterThan(1);
    expect(new Set(ids).size).toBe(ids.length);
    for (const svg of container.querySelectorAll('svg')) {
      const own = [...svg.querySelectorAll('[id]')].map((node) => node.id);
      for (const match of svg.innerHTML.matchAll(/url\(#([^)]+)\)/gu)) expect(own).toContain(match[1]);
    }
  });
});
