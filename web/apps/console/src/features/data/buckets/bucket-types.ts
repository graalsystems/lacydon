// SPDX-License-Identifier: Apache-2.0
import type { ContractBucketUri } from './bucket-api';

/** `Uri` types of the contract (discriminant of `Uri` in `merged.yaml`). */
export const BUCKET_TYPES = ['s3', 'managed', 'azure', 'gcp', 'generic'] as const;
export type BucketType = (typeof BUCKET_TYPES)[number];

export const bucketType = (uri: ContractBucketUri | undefined): BucketType | 'unknown' =>
  BUCKET_TYPES.find((type) => type === uri?.type) ?? 'unknown';

/**
 * Tabs of a bucket's detail. The active tab and the current folder live in the URL.
 * "Definition" (2026-10-23): name, description, tags, endpoint and region as JSON Patch.
 */
export const BUCKET_TABS = ['files', 'summary', 'definition'] as const;
export type BucketTab = (typeof BUCKET_TABS)[number];

export const isBucketTab = (value: unknown): value is BucketTab =>
  typeof value === 'string' && (BUCKET_TABS as readonly string[]).includes(value);

/** Beyond that, `listObjectsV2` without a continuation token has cut the list (review DM-06). */
export const BACKEND_LISTING_CAP = 1_000;
