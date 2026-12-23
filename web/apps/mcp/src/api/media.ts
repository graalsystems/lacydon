// SPDX-License-Identifier: Apache-2.0
/**
 * Vendor media types of the contract: `application/vnd.graal.systems.v1.<resource>+json`.
 * The values come from `backend/protocol/src/main/resources/merged.yaml` — they are not
 * made up: `test/contract.test.ts` checks each one against the matching operation.
 */
export const MEDIA = {
  project: 'application/vnd.graal.systems.v1.project+json',
  job: 'application/vnd.graal.systems.v1.job+json',
  // ADR 0105, lot H5: the report of an Oozie import.
  oozieimport: 'application/vnd.graal.systems.v1.oozieimport+json',
  jobrun: 'application/vnd.graal.systems.v1.jobrun+json',
  log: 'application/vnd.graal.systems.v1.log+json',
  result: 'application/vnd.graal.systems.v1.result+json',
  layer: 'application/vnd.graal.systems.v1.layer+json',
  database: 'application/vnd.graal.systems.v1.database+json',
  table: 'application/vnd.graal.systems.v1.table+json',
  field: 'application/vnd.graal.systems.v1.field+json',
  bucket: 'application/vnd.graal.systems.v1.bucket+json',
  file: 'application/vnd.graal.systems.v1.file+json',
  costs: 'application/vnd.graal.systems.v1.costs+json',
  blobmetadata: 'application/vnd.graal.systems.v1.blobmetadata+json',
  notification: 'application/vnd.graal.systems.v1.notification+json',
  instanceType: 'application/vnd.graal.systems.v1.instance-type+json',
  identity: 'application/vnd.graal.systems.v1.identity+json',
  identityProvider: 'application/vnd.graal.systems.v1.identity-provider+json',
  mfaPolicy: 'application/vnd.graal.systems.v1.mfa-policy+json',
  infrastructure: 'application/vnd.graal.systems.v1.infrastructure+json',
  stats: 'application/vnd.graal.systems.v1.stats+json',
  event: 'application/vnd.graal.systems.v1.event+json',
  jobrunWithJob: 'application/vnd.graal.systems.v1.jobrun-with-job+json',
  workflow: 'application/vnd.graal.systems.v1.workflow+json',
  workflowrun: 'application/vnd.graal.systems.v1.workflowrun+json',
  datawarehouse: 'application/vnd.graal.systems.v1.datawarehouse+json',
  query: 'application/vnd.graal.systems.v1.query+json',
  workspace: 'application/vnd.graal.systems.v1.workspace+json',
  endpoint: 'application/vnd.graal.systems.v1.endpoint+json',
  experiment: 'application/vnd.graal.systems.v1.experiment+json',
  experimentrun: 'application/vnd.graal.systems.v1.experimentrun+json',
  runmetric: 'application/vnd.graal.systems.v1.runmetric+json',
  runparam: 'application/vnd.graal.systems.v1.runparam+json',
  model: 'application/vnd.graal.systems.v1.model+json',
  modelversion: 'application/vnd.graal.systems.v1.modelversion+json',
  session: 'application/vnd.graal.systems.v1.session+json',
  sessioncell: 'application/vnd.graal.systems.v1.sessioncell+json',
  sessionresult: 'application/vnd.graal.systems.v1.sessionresult+json',
  secret: 'application/vnd.graal.systems.v1.secret+json',
  runtime: 'application/vnd.graal.systems.v1.runtime+json',
  runtimeversion: 'application/vnd.graal.systems.v1.runtimeversion+json',
  quota: 'application/vnd.graal.systems.v1.quota+json',
  usage: 'application/vnd.graal.systems.v1.usage+json',
  auditlog: 'application/vnd.graal.systems.v1.auditlog+json',
  auditaction: 'application/vnd.graal.systems.v1.auditaction+json',
  // Lot L01 — billing.
  invoice: 'application/vnd.graal.systems.v1.invoice+json',
  transaction: 'application/vnd.graal.systems.v1.transaction+json',
  paymentmethod: 'application/vnd.graal.systems.v1.paymentmethod+json',
  // Lot L07 (2026-10-10): data connections, lineage, quality, per-step preview.
  connection: 'application/vnd.graal.systems.v1.connection+json',
  connectionTest: 'application/vnd.graal.systems.v1.connection-test+json',
  connectionInspection: 'application/vnd.graal.systems.v1.connection-inspection+json',
  lineage: 'application/vnd.graal.systems.v1.lineage+json',
  quality: 'application/vnd.graal.systems.v1.quality+json',
  preview: 'application/vnd.graal.systems.v1.preview+json',
  // ADR 0085 (lot E5, 2026-10-19) : devices edge, en lecture.
  device: 'application/vnd.graal.systems.v1.device+json',
  // Catalog governance layer (contract 929e8437, 2026-10-19).
  catalogsync: 'application/vnd.graal.systems.v1.catalogsync+json',
  tablesnapshot: 'application/vnd.graal.systems.v1.tablesnapshot+json',
  tablestatistics: 'application/vnd.graal.systems.v1.tablestatistics+json',
  tablepreview: 'application/vnd.graal.systems.v1.tablepreview+json',
  tablefacets: 'application/vnd.graal.systems.v1.tablefacets+json',
  glossaryterm: 'application/vnd.graal.systems.v1.glossaryterm+json',
  // ADR 0114, lot K2 (2026-11-25): Kerberos realms and identities, read-only.
  kerberosRealm: 'application/vnd.graal.systems.v1.kerberos-realm+json',
  kerberosIdentity: 'application/vnd.graal.systems.v1.kerberos-identity+json',
  error: 'application/vnd.graal.systems.v1.error+json',
} as const;

/**
 * Plain `application/json`: the media type of orchestration operations (backfills, step
 * attempts, triggers — lot of 2026-10-10). Their router (`OrchestrationRestApiConfig`) has no
 * media predicate and the contract declares only this type: the tools set it EXPLICITLY in
 * `Accept` as in `Content-Type`, rather than the mutator's default `application/*+json`.
 * `test/contract.test.ts` checks that the contract declares no other one for these operations.
 */
export const JSON_MEDIA = 'application/json';

/** Edits go as RFC 6902 JSON Patch (rule 5 of `web/CLAUDE.md`), never as PUT. */
export const JSON_PATCH = 'application/json-patch+json;charset=UTF-8';
