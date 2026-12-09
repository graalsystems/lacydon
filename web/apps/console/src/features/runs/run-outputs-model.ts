// SPDX-License-Identifier: Apache-2.0
import type { ContractRun } from '@/api/contract';
import type { ContractBucket } from '@/features/data/buckets/bucket-api';

/**
 * Un fichier produit par le run, tel que le run le déclare dans son résumé (`GRAAL_RUN_RESULTS`,
 * rangé par graal-api dans `run.metadata.results.outputs`) : un job `sas` y liste son listing, ses
 * rapports ODS (HTML, EXCEL, CSV) et ses exports, et l'`uri` `s3://…` où il les a publiés (`output`).
 */
export type RunOutput = { kind: string; name: string; bytes?: number; uri?: string };

/** Les sorties déclarées, lues prudemment : `results` est écrit par le run, pas par graal. */
export function runOutputs(run: ContractRun | undefined): RunOutput[] {
  const metadata = (run?.metadata ?? {}) as Record<string, unknown>;
  const results = metadata['results'];
  if (typeof results !== 'object' || results === null) return [];
  const outputs = (results as Record<string, unknown>)['outputs'];
  if (!Array.isArray(outputs)) return [];
  return outputs.flatMap((item): RunOutput[] => {
    if (typeof item !== 'object' || item === null) return [];
    const entry = item as Record<string, unknown>;
    if (typeof entry['name'] !== 'string' || entry['name'] === '') return [];
    return [
      {
        name: entry['name'],
        kind: typeof entry['kind'] === 'string' ? entry['kind'] : 'FILE',
        ...(typeof entry['bytes'] === 'number' ? { bytes: entry['bytes'] } : {}),
        ...(typeof entry['uri'] === 'string' && entry['uri'].startsWith('s3://')
          ? { uri: entry['uri'] }
          : {}),
      },
    ];
  });
}

export type OutputLocation = { bucketId: string; key: string; folder: string };

/**
 * Où lire une sortie `s3://<bucket>/<clé>` dans l'explorateur : le bucket du locataire dont l'URI
 * (`s3://<bucket>[/<base>]`, comme `LowCodeS3Credentials.s3BucketName`) nomme ce bucket S3, et la
 * clé RELATIVE à sa base — l'explorateur parle en chemins sous cette base. Aucun bucket, ou une clé
 * hors de sa base : `undefined` (l'URI reste affichée).
 */
export function locateOutput(uri: string, buckets: readonly ContractBucket[]): OutputLocation | undefined {
  const match = /^s3:\/\/([^/]+)\/(.+)$/u.exec(uri);
  if (!match) return undefined;
  const [, name, key] = match as unknown as [string, string, string];
  for (const bucket of buckets) {
    const base = /^s3:\/\/([^/]+)(?:\/(.*))?$/u.exec(bucket.uri?.path ?? '');
    if (!bucket.id || !base || base[1] !== name) continue;
    const prefix = (base[2] ?? '').replace(/^\/+|\/+$/gu, '');
    const rooted = prefix ? `${prefix}/` : '';
    if (!key.startsWith(rooted)) continue;
    const relative = key.slice(rooted.length);
    const slash = relative.lastIndexOf('/');
    return { bucketId: bucket.id, key: relative, folder: slash >= 0 ? relative.slice(0, slash + 1) : '' };
  }
  return undefined;
}
