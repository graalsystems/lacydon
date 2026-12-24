// SPDX-License-Identifier: Apache-2.0
import type { ContractFileOrDirectory } from './bucket-api';

/**
 * Explorer paths. The backend speaks in **S3 prefixes**: the root is `''` (sent as `/`),
 * a directory ends with `/` and never starts with `/` (`S3BucketStorageAdapter#getPath`).
 * The console URL carries this prefix as is (`?path=raw/eco2mix/`).
 */
export function normalizePrefix(path: string | null | undefined): string {
  const trimmed = (path ?? '').replace(/^\/+/u, '');
  if (!trimmed) return '';
  return trimmed.endsWith('/') ? trimmed : `${trimmed}/`;
}

/** Breadcrumb: the root, then one segment per directory (`raw/`, `raw/eco2mix/`). */
export function breadcrumbOf(prefix: string): { label: string; path: string }[] {
  const segments = normalizePrefix(prefix).split('/').filter(Boolean);
  return segments.map((label, index) => ({ label, path: `${segments.slice(0, index + 1).join('/')}/` }));
}

/** Parent directory of a prefix (`raw/eco2mix/` → `raw/`, `raw/` → `''`). */
export function parentOf(prefix: string): string {
  const segments = normalizePrefix(prefix).split('/').filter(Boolean);
  segments.pop();
  return segments.length > 0 ? `${segments.join('/')}/` : '';
}

/** Displayed name: the last segment, without the trailing slash for a directory. */
export function displayName(entry: ContractFileOrDirectory): string {
  const raw = entry.name || entry.path || '';
  const segments = raw.split('/').filter(Boolean);
  return segments.at(-1) ?? raw;
}

/** Full path of an entry (S3 key of an object, prefix of a directory). */
export function entryPath(entry: ContractFileOrDirectory, prefix: string): string {
  if (entry.path) return entry.path.replace(/^\/+/u, '');
  return `${normalizePrefix(prefix)}${entry.name ?? ''}`;
}
