// SPDX-License-Identifier: Apache-2.0
/**
 * @graal/api — REST client of the console.
 *
 * J1 foundation: mutator, tenant, errors, JSON Patch, Spring pagination, and the frozen contract
 * in `contract/`. The typed client (`src/generated/`) is produced by orval from
 * `contract/merged.yaml` — see `orval.config.ts` and `docs/design/spikes.md` (spike a).
 */
export { ApiError, parseRetryAfter } from './http-error';
export {
  ACCEPT_JSON,
  apiFetch,
  apiRequest,
  setApiBaseUrl,
  VND_PREFIX,
  vndMediaType,
  type RequestConfig,
} from './mutator';
export { toJsonPatch, type JsonPatchOperation } from './json-patch';
export { fetchAllPages, toPage, type NormalizedPage, type PageParams, type SpringPage } from './page';
export { getAccessToken, getCurrentTenant, setAccessToken, setCurrentTenant } from './tenant';
