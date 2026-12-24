// SPDX-License-Identifier: Apache-2.0
import type { ContractRun } from '@/api/contract';
import type { ContractBucket } from '@/features/data/buckets/bucket-api';

/**
 * A file produced by the run, as the run declares it in its summary (`GRAAL_RUN_RESULTS`,
 * stored by graal-api in `run.metadata.results.outputs`): a `sas` job lists there its listing, its
 * ODS reports (HTML, EXCEL, CSV) and its exports, and the `s3://…` `uri` where it published them (`output`).
 */
export type RunOutput = { kind: string; name: string; bytes?: number; uri?: string };

/** The declared outputs, read cautiously: `results` is written by the run, not by graal. */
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
 * Where to read an `s3://<bucket>/<key>` output in the explorer: the tenant bucket whose URI
 * (`s3://<bucket>[/<base>]`, like `LowCodeS3Credentials.s3BucketName`) names this S3 bucket, and the
 * key RELATIVE to its base — the explorer speaks in paths under that base. No bucket, or a key
 * outside its base: `undefined` (the URI stays shown).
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
