// SPDX-License-Identifier: Apache-2.0
/**
 * @graal/api — client REST de la console.
 *
 * Fondation J1 : mutator, tenant, erreurs, JSON Patch, pagination Spring, et le contrat figé
 * dans `contract/`. Le client typé (`src/generated/`) est produit par orval à partir de
 * `contract/merged.yaml` — voir `orval.config.ts` et `docs/design/spikes.md` (spike a).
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
