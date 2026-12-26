// SPDX-License-Identifier: Apache-2.0
import { readdirSync, readFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { describe, expect, it } from 'vitest';
import { parse } from 'yaml';
import { JSON_MEDIA, MEDIA } from '../src/api/media.ts';
import { isSecretKey } from '../src/api/redact.ts';
import { REFUSED_CONNECTION_FIELDS } from '../src/tools/connections.ts';
import {
  DEFAULT_TOOL_COUNT,
  DESTRUCTIVE_TOOL_COUNT,
  exposedTools,
  READ_TOOL_COUNT,
  TOOLS,
  TOOL_COUNT,
  WRITE_TOOL_COUNT,
} from '../src/tools/index.ts';
import { LIVE_TOOLS } from './live-tools.ts';
import { RESOURCE_OPERATIONS } from '../src/resources.ts';

/**
 * The contract is authoritative. This test is the guard that prevents a tool from relying on a
 * guessed operation: each (method, path, operationId) triple declared by a tool must exist
 * identically in `backend/protocol/src/main/resources/merged.yaml`.
 *
 * It also checks the design invariants of ADR 0022: the tool count, no tool
 * backed by an operation the backend does not serve (501 fallback), and `DELETE` reserved to tools
 * marked destructive — themselves registered only opt-in.
 */

const here = dirname(fileURLToPath(import.meta.url));
const repoRoot = resolve(here, '../../../..');

// The reference contract is the backend's; the frozen copy in `packages/api` serves as a fallback
// as long as the two are not synchronized (they differ today, see README).
const CANDIDATES = [
  join(repoRoot, 'backend/protocol/src/main/resources/merged.yaml'),
  join(repoRoot, 'web/packages/api/contract/merged.yaml'),
];

function loadContract(): {
  paths: Record<
    string,
    Record<
      string,
      { operationId?: string; responses?: Record<string, { content?: Record<string, unknown> }> }
    >
  >;
} {
  for (const candidate of CANDIDATES) {
    try {
      return parse(readFileSync(candidate, 'utf8')) as ReturnType<typeof loadContract>;
    } catch {
      continue;
    }
  }
  throw new Error(`Contract not found. Looked for: ${CANDIDATES.join(', ')}`);
}

const contract = loadContract();

/**
 * The operations the backend does not serve (they answer 501 through the contract fallback). The
 * source is `backend/app/src/test/resources/contract/operations-without-router.txt`, pinned by
 * `OpenApiContractCoverageTest`; as long as it is not on `main` (and in CI, whose clone is
 * sparse), the dated copy in `test/fixtures/` is authoritative.
 */
function loadUnserved(): { source: string; operations: Set<string> } {
  for (const candidate of [
    join(repoRoot, 'backend/app/src/test/resources/contract/operations-without-router.txt'),
    join(here, 'fixtures/operations-without-router.txt'),
  ]) {
    try {
      const lines = readFileSync(candidate, 'utf8')
        .split('\n')
        .map((line) => line.trim())
        .filter((line) => line && !line.startsWith('#'));
      return { source: candidate, operations: new Set(lines) };
    } catch {
      continue;
    }
  }
  throw new Error('List of operations without a router not found.');
}

const unserved = loadUnserved();

describe('contract', () => {
  it('the loaded contract is indeed that of graal (at least 276 paths, 462 operations)', () => {
    const methods = ['get', 'post', 'put', 'patch', 'delete', 'head', 'options'];
    const operations = Object.values(contract.paths).flatMap((path) =>
      Object.keys(path).filter((key) => methods.includes(key)),
    );
    // 198 and 342 until C7 (2026-09-28), which added /data and /data?download: four
    // operations the backend served without the contract declaring them. 201 and 347 with
    // rotateIdentitySecret (2026-09-29); 202 and 348 with findAuditActions (R2.4, 2026-09-30);
    // 203 and 349 with queryDataWarehouse (ADR 0020 §5, 2026-10-01); 205 and 352 with
    // group membership (debt 18, 2026-10-03); 206 and 360 with the off-contract routes
    // reviewed (debt 52, 2026-10-03); 207 and 361 with reprovisionTenantStorage (2026-10-03);
    // 209 and 363 with startWorkspace and stopWorkspace (debt 58, 2026-10-06); 210 and 364 with
    // createTicketChallenge (ALTCHA challenge of tickets without an account, SEC-8, 2026-10-06); 212 and 366
    // with getMetricsForWorkspace and getMetricsForEndpoint (ADR 0053, 2026-10-10); 212 and 367 with
    // stripeWebhook and updateTransaction, minus weird (POST /unused, ADR 0035), lot L01, 2026-10-10;
    // 214 and 369 with cancelInvoice and createSepaDirectDebits (L01 wave 2, ADR 0038); 217 and 373
    // with exportAuditActions and the routes of lot L09 (F8.10, F8.12, ADR 0039), integration of
    // 2026-10-14; at least 220 and 381 with orchestration (2026-10-10): backfills of a job and of a
    // workflow (8), step attempts (1), triggers (8).
    // At least 265 and 448 with the ai context of ADR 0080 (LLM gateway, RAG, agents, drift, L08);
    // 276 and 462 with lot L07 (connections, lineage, quality, preview) and L12, integration of 2026-10-14.
    // Since 2026-10-10, a FLOOR, like ContractStabilityTest on the backend side: the
    // lots add operations in parallel, and the contract only grows (rule 1) — a
    // REMOVED operation still fails this test.
    expect(Object.keys(contract.paths).length).toBeGreaterThanOrEqual(276);
    expect(operations.length).toBeGreaterThanOrEqual(462);
  });

  it.each(TOOLS.flatMap((tool) => tool.operations.map((operation) => [tool.name, operation] as const)))(
    '%s → %o exists in the contract',
    (_name, operation) => {
      const path = contract.paths[operation.path];
      expect(path, `path absent from the contract: ${operation.path}`).toBeDefined();
      const method = path![operation.method.toLowerCase()];
      expect(method, `method missing: ${operation.method} ${operation.path}`).toBeDefined();
      expect(method!.operationId).toBe(operation.operationId);
    },
  );

  it.each(TOOLS.flatMap((tool) => tool.operations.map((operation) => [tool.name, operation] as const)))(
    '%s → %o: the media type used is that of the contract',
    (_name, operation) => {
      const declared = new Set(
        Object.values(
          contract.paths[operation.path]![operation.method.toLowerCase()]!.responses ?? {},
        ).flatMap((response) => Object.keys(response.content ?? {})),
      );
      // All the called operations return at least one vendor media type known to MEDIA.
      const known = new Set<string>(Object.values(MEDIA));
      const vendor = [...declared].filter((type) => type.startsWith('application/vnd.graal.systems.'));
      const unknownTypes = vendor.filter((type) => !known.has(type) && type !== MEDIA.error);
      expect(
        unknownTypes,
        `media types not declared in src/api/media.ts: ${unknownTypes.join(', ')}`,
      ).toEqual([]);
    },
  );
});

describe('the resources (ADR 0123) only read contract operations', () => {
  it.each(RESOURCE_OPERATIONS.map((operation) => [operation.operationId, operation] as const))(
    '%s exists in the contract, as GET, outside the 501 fallback',
    (_id, operation) => {
      expect(operation.method).toBe('GET');
      const method = contract.paths[operation.path]?.[operation.method.toLowerCase()];
      expect(method, `${operation.method} ${operation.path} absent from the contract`).toBeDefined();
      expect(method!.operationId).toBe(operation.operationId);
      const line = `${operation.method} ${operation.path} ${operation.operationId}`;
      expect(unserved.operations.has(line), `${line} answers 501`).toBe(false);
    },
  );
});

describe('the backend serves every operation called', () => {
  // 67 lines as of 2026-09-28; EMPTY since the integration of 2026-10-14 (L01 serves Stripe and removes
  // `weird`, L02 serves /models and /sessions): we check that the file was read, not that it is full.
  it('the list of operations without a router is loaded (empty since 2026-10-14)', () => {
    expect(unserved.source).toMatch(/operations-without-router\.txt$/u);
    expect(unserved.operations.size).toBe(0);
  });

  it.each(TOOLS.flatMap((tool) => tool.operations.map((operation) => [tool.name, operation] as const)))(
    '%s → %o is not an operation of the 501 fallback',
    (_name, operation) => {
      const line = `${operation.method} ${operation.path} ${operation.operationId}`;
      expect(unserved.operations.has(line), `${line} answers 501 (${unserved.source})`).toBe(false);
    },
  );
});

/** Stops without loss, reversible by a tool of the catalog (ADR 0033). */
const REVERSIBLE = new Set(['stop_workspace', 'stop_datastore']);

describe('design rules', () => {
  it('146 tools: 100 read, 46 write including 7 destructive (test_connection reclassified as write on 2026-11-26: it launches a test run; ADR 0114 K2: list_kerberos_realms, list_kerberos_identities; ADR 0120 lot 5: list_datastores, get_datastore, list_datastore_engines, create_datastore, scale_datastore, start_datastore, stop_datastore; ADR 0114 KG2e: kerberos_kdc_status, kerberos_client_config; ADR 0105 H5: import_oozie; ADR 0081 amended on 2026-10-19: set_job_notifications; ADR 0083 §4: get_run_report; ADR 0085: list_devices, get_device; catalog governance of 2026-10-19: +5 reads, +5 writes; ADR 0095: get_secret_store, check_secret_store; ADR 0102: validate_workflow, create_workflow, update_workflow, decide_workflow_step; ADR 0102 §6: get_workflow_revisions)', () => {
    // +10 on 2026-10-19 (contract 929e8437): +5 reads (preview_table, get_table_statistics,
    // get_table_history, list_glossary_terms, get_glossary_term), +5 writes (set_table_owner,
    // set_table_tags, set_column_classification, certify_table, synchronize_catalog), none destructive.
    // +2 on 2026-10-27 (ADR 0095): get_secret_store, check_secret_store — two reads, no write:
    // designating, migrating or removing a vault remain human actions (credentials never go
    // through an agent).
    // +4 on 2026-11-03 (ADR 0102): validate_workflow (read, stateless POST), create_workflow,
    // update_workflow (apply by name, PUT) and decide_workflow_step (notified writes, none destructive).
    // +1 on 2026-11-04 (ADR 0102 §6): get_workflow_revisions (reading a workflow's revisions).
    // +2 on 2026-11-09 (ADR 0114, KG2e): kerberos_kdc_status, kerberos_client_config — two reads; no
    // certificate issuance, no keytab, no KDC administration action (test below).
    // +7 on 2026-11-14 (ADR 0120, lot 5): list_datastores, get_datastore, list_datastore_engines (reads),
    // create_datastore, scale_datastore, start_datastore, stop_datastore (writes; stop keeps the volumes,
    // reversible). Deleting a data store and setting the engine policy remain human actions (test below).
    // +2 on 2026-11-25 (ADR 0114, lot K2, PR 5): list_kerberos_realms, list_kerberos_identities — two reads;
    // no write of a realm or identity (test below). `create_connection` gains `kerberos_identity_id`.
    // 2026-11-26 (ADR 0081, history): `test_connection` moves from read to write — testing a kerberized
    // (ADR 0114 K4) or http-in-run (ADR 0071) connection launches a run that consumes quota. Same total, same
    // default.
    expect(READ_TOOL_COUNT).toBe(100);
    expect(WRITE_TOOL_COUNT).toBe(46); // +1: import_oozie (ADR 0105 H5); +4: managed data stores (ADR 0120); +1: test_connection
    expect(DESTRUCTIVE_TOOL_COUNT).toBe(7);
    expect(TOOL_COUNT).toBe(146);
    expect(DEFAULT_TOOL_COUNT).toBe(139);
  });

  it('managed data stores (ADR 0120): three reads, four writes, and NEVER deletion or engine policy', () => {
    for (const name of ['list_datastores', 'get_datastore', 'list_datastore_engines'])
      expect(TOOLS.find((tool) => tool.name === name)?.readOnly, name).toBe(true);
    for (const name of ['create_datastore', 'scale_datastore', 'start_datastore', 'stop_datastore']) {
      const tool = TOOLS.find((item) => item.name === name);
      expect(tool?.readOnly, name).toBe(false);
      expect(tool?.destructive ?? false, name).toBe(false);
    }
    // Deleting a data store (volumes included) and setting the engine policy (platform administrator,
    // Neo4j Enterprise license attestation) remain human actions, in the console.
    const humanOnly = new Set([
      'deleteDataStore',
      'setDataStoreEngineDefaultPolicy',
      'setDataStoreEngineTenantPolicy',
      'deleteDataStoreEngineTenantPolicy',
    ]);
    for (const tool of TOOLS)
      for (const operation of tool.operations)
        expect(humanOnly.has(operation.operationId), `${tool.name} → ${operation.operationId}`).toBe(false);
  });

  it('managed Kerberos (ADR 0114, KG2e): two reads, and NEVER certificate or keytab issuance nor any action on the KDC', () => {
    for (const name of ['kerberos_kdc_status', 'kerberos_client_config']) {
      const tool = TOOLS.find((item) => item.name === name);
      expect(tool, name).toBeDefined();
      expect(tool!.readOnly, name).toBe(true);
      expect(
        tool!.operations.every((operation) => operation.method === 'GET'),
        name,
      ).toBe(true);
    }
    // The addendum of 2026-11-08: a PKINIT certificate is requested from the user's workstation (`graal kinit`),
    // which keeps its private key; creating, modifying, deleting the KDC or a principal, a keytab: human actions
    // (console).
    const humanOnly = new Set([
      'issueKerberosUserCertificate',
      'createManagedKdc',
      'updateManagedKdc',
      'deleteManagedKdc',
      'createManagedKdcPrincipal',
      'deleteManagedKdcPrincipal',
      'rotateManagedKdcPrincipal',
      'downloadManagedKdcKeytab',
    ]);
    for (const tool of TOOLS) {
      for (const operation of tool.operations) {
        expect(humanOnly.has(operation.operationId), `${tool.name} → ${operation.operationId}`).toBe(false);
        if (operation.path.startsWith('/kerberos'))
          expect(operation.method, `${tool.name} → ${operation.path}`).toBe('GET');
        expect(operation.path.includes('/certificate'), `${tool.name} → ${operation.path}`).toBe(false);
        expect(operation.path.includes('/keytab'), `${tool.name} → ${operation.path}`).toBe(false);
      }
    }
  });

  it('Kerberos realms and identities (ADR 0114, K2): two GET reads, and NEVER creation, modification or deletion', () => {
    const reads: Record<string, string> = {
      list_kerberos_realms: 'findKerberosRealms',
      list_kerberos_identities: 'findKerberosIdentities',
    };
    for (const [name, operationId] of Object.entries(reads)) {
      const tool = TOOLS.find((item) => item.name === name);
      expect(tool, name).toBeDefined();
      expect(tool!.readOnly, name).toBe(true);
      expect(tool!.destructive ?? false, name).toBe(false);
      expect(tool!.operations.map((operation) => [operation.method, operation.operationId])).toEqual([
        ['GET', operationId],
      ]);
    }
    // A realm is declared, an identity designates a keytab or a service password: human actions (console).
    const humanOnly = new Set([
      'createKerberosRealm',
      'updateKerberosRealm',
      'deleteKerberosRealm',
      'createKerberosIdentity',
      'updateKerberosIdentity',
      'deleteKerberosIdentity',
    ]);
    for (const tool of TOOLS) {
      for (const operation of tool.operations) {
        expect(humanOnly.has(operation.operationId), `${tool.name} → ${operation.operationId}`).toBe(false);
        if (operation.path.includes('/kerberos-identities') || operation.path.startsWith('/kerberos/realms'))
          expect(operation.method, `${tool.name} → ${operation.path}`).toBe('GET');
      }
    }
    // `create_connection` accepts the identity by its id, never by a key value.
    const create = TOOLS.find((tool) => tool.name === 'create_connection')!;
    expect(Object.keys(create.inputShape)).toContain('kerberos_identity_id');
  });

  it('managed Kerberos: the SOURCE of the tools names neither `me/certificate` nor a keytab (undeclared calls included)', () => {
    const dir = fileURLToPath(new URL('../src/tools/', import.meta.url));
    const offenders = readdirSync(dir)
      .filter((file) => file.endsWith('.ts'))
      .filter((file) =>
        /me\/certificate|\/keytab\b|issueKerberosUserCertificate/u.test(
          readFileSync(`${dir}${file}`, 'utf8'),
        ),
      )
      // `kerberos.ts` NAMES them in its header comment to say that it never calls them: only its
      // lines of code count.
      .filter(
        (file) =>
          file !== 'kerberos.ts' ||
          readFileSync(`${dir}${file}`, 'utf8')
            .split('\n')
            .some((line) => !/^\s*(\*|\/\/|\/\*)/u.test(line) && /me\/certificate|\/keytab\b/u.test(line)),
      );
    expect(offenders).toEqual([]);
  });

  it('edge devices (ADR 0085): two reads, and no tool enrolls, modifies or deletes a device', () => {
    for (const name of ['list_devices', 'get_device']) {
      const tool = TOOLS.find((item) => item.name === name);
      expect(tool, name).toBeDefined();
      expect(tool!.readOnly, name).toBe(true);
      expect(
        tool!.operations.every((operation) => operation.method === 'GET'),
        name,
      ).toBe(true);
    }
    // ADR 0027 M12, ADR 0085 "The journey": enrollment (code, CSR, install command),
    // the `trusted` switch and deletion remain human actions.
    const humanOnly = new Set([
      'createDevice',
      'updateDevice',
      'deleteDeviceById',
      'createEnrollment',
      'enrollEdgeDevice',
      'getEdgeInstallScript',
    ]);
    for (const tool of TOOLS) {
      for (const operation of tool.operations)
        expect(humanOnly.has(operation.operationId), `${tool.name} → ${operation.operationId}`).toBe(false);
      expect(
        tool.operations.some((operation) => operation.path.startsWith('/enrollments')),
        tool.name,
      ).toBe(false);
    }
  });

  it('the tools of ADR 0080 §7 are there, all read', () => {
    const added = [
      'llm_chat',
      'list_llm_models',
      'list_rag_indexes',
      'search_documents',
      'ask_documents',
      'generate_pipeline',
      'describe_table',
      'get_drift',
      'list_agents',
      'list_agent_activity',
      'get_approval_status',
      'run_agent',
    ];
    for (const name of added) {
      const tool = TOOLS.find((item) => item.name === name);
      expect(tool, name).toBeDefined();
      expect(tool!.readOnly, name).toBe(true);
    }
  });

  it('every write accepts approval_id (replay of an approved action, ADR 0080 §6), no read does', () => {
    // `get_approval_status` takes it too, but to READ the approval: it replays nothing.
    for (const tool of TOOLS.filter((item) => item.name !== 'get_approval_status')) {
      expect(Object.keys(tool.inputShape).includes('approval_id'), tool.name).toBe(!tool.readOnly);
    }
  });

  it('no tool exposes the decision on an approval nor policy administration', () => {
    const humanOnly = new Set([
      'approveAgentAction',
      'rejectAgentAction',
      'createAgentPolicy',
      'updateAgentPolicy',
      'deleteAgentPolicy',
      'revokeAgent',
      'restoreAgent',
      'createLlmKey',
      'saveLlmBudget',
    ]);
    for (const tool of TOOLS) {
      for (const operation of tool.operations)
        expect(humanOnly.has(operation.operationId), tool.name).toBe(false);
    }
  });

  it('the 12 original tools (ADR 0012 minus search, ADR 0026) keep their names and order, at the head of the catalog', () => {
    const names = TOOLS.map((tool) => tool.name);
    expect(names.filter((name) => (LIVE_TOOLS as readonly string[]).includes(name))).toEqual([...LIVE_TOOLS]);
    expect(names.slice(0, 8)).toEqual(LIVE_TOOLS.slice(0, 8));
  });

  it('names are unique and in snake_case', () => {
    const names = TOOLS.map((tool) => tool.name);
    expect(new Set(names).size).toBe(names.length);
    for (const name of names) expect(name).toMatch(/^[a-z]+(_[a-z]+)*$/);
  });

  it('DELETE is only called by a destructive tool, and a destructive tool is a write', () => {
    for (const tool of TOOLS) {
      const deletes = tool.operations.some((operation) => operation.method === 'DELETE');
      if (deletes) expect(tool.destructive, `${tool.name} appelle DELETE`).toBe(true);
      // `stop_workspace` is the only, explicit, exception: the stopped workspace keeps its files and
      // `start_workspace` brings it back (ADR 0033) — nothing is lost, it is not destructive.
      if (/^(delete|remove|destroy|drop|purge|cancel|stop)_/.test(tool.name) && !REVERSIBLE.has(tool.name)) {
        expect(tool.destructive, `${tool.name} has a destructive name`).toBe(true);
      }
      if (tool.destructive) expect(tool.readOnly, tool.name).toBe(false);
    }
  });

  it('the destructive tools are exactly these, and absent by default', () => {
    expect(TOOLS.filter((tool) => tool.destructive).map((tool) => tool.name)).toEqual([
      'cancel_run',
      'cancel_workflow_run',
      'delete_workspace',
      'delete_bucket_file',
      'delete_session',
      'cancel_backfill',
      'delete_trigger',
    ]);
    expect(exposedTools(false).some((tool) => tool.destructive)).toBe(false);
    expect(exposedTools(true)).toHaveLength(TOOL_COUNT);
  });

  it('a read tool calls no PUT, PATCH or DELETE', () => {
    for (const tool of TOOLS.filter((item) => item.readOnly)) {
      for (const operation of tool.operations) {
        expect(['PUT', 'PATCH', 'DELETE'], `${tool.name} appelle ${operation.method}`).not.toContain(
          operation.method,
        );
      }
    }
  });

  it('PUT is only called by update_workflow, on apply by name (ADR 0102): an edit remains a JSON Patch', () => {
    const putting = TOOLS.flatMap((tool) =>
      tool.operations
        .filter((operation) => operation.method === 'PUT')
        .map((operation) => [tool.name, operation.operationId]),
    );
    expect(putting).toEqual([['update_workflow', 'applyWorkflowByName']]);
  });

  it('only sixteen read tools call a POST: secret vault check, low-code, read SQL, model prediction, connection test and inspection, LLM gateway, RAG, assistants and agents, workflow validation, stateless', () => {
    const posting = TOOLS.filter(
      (tool) => tool.readOnly && tool.operations.some((operation) => operation.method === 'POST'),
    ).map((tool) => tool.name);
    expect(posting).toEqual([
      'verify_lowcode',
      'generate_lowcode_code',
      // ADR 0095: the check writes and reads back a control value in the CUSTOMER's vault; nothing in graal.
      'check_secret_store',
      'render_template',
      'verify_dag',
      'query_sql',
      // `callProxyInfer` (ADR 0063): querying a model writes nothing, under the READ permission of the endpoint.
      'predict',
      // ADR 0080: a completion, a search, a PROPOSED DAG or description create nothing.
      'llm_chat',
      'search_documents',
      'ask_documents',
      'generate_pipeline',
      'describe_table',
      'run_agent',
      // Lot L07: graal-api opens the connection, lists or reads a sample, and writes nothing. `test_connection`
      // is no longer among them since 2026-11-26: testing a kerberized or http-in-run connection LAUNCHES A RUN
      // (write).
      'inspect_connection',
      // ADR 0102: validating a workflow definition writes nothing (POST …/workflows/validate).
      'validate_workflow',
    ]);
  });

  it('every write notifies: it declares POST /notifications', () => {
    for (const tool of TOOLS.filter((item) => !item.readOnly)) {
      expect(
        tool.operations.some((operation) => operation.operationId === 'sendNotification'),
        tool.name,
      ).toBe(true);
    }
  });

  it('only two tools pierce the anti-secrets filter: create_trigger and set_job_notifications (secret of a webhook, returned at creation)', () => {
    expect(TOOLS.filter((tool) => tool.revealsSecret).map((tool) => tool.name)).toEqual([
      'create_trigger',
      'set_job_notifications',
    ]);
    // Neither of them rereads a secret: they return what creation sends back, once.
    const alerts = TOOLS.find((tool) => tool.name === 'set_job_notifications')!;
    expect(alerts.destructive).not.toBe(true);
    // And it relies on no secret READ operation: it only returns what
    // creation sends back once (no rotation, no reread).
    const trigger = TOOLS.find((tool) => tool.name === 'create_trigger')!;
    expect(trigger.operations.map((operation) => operation.operationId)).not.toContain('rotateTriggerSecret');
    expect(trigger.destructive).not.toBe(true);
  });

  it('no tool calls the public webhook (callTriggerHook): the external sender signs it', () => {
    for (const tool of TOOLS) {
      expect(
        tool.operations.map((operation) => operation.operationId),
        tool.name,
      ).not.toContain('callTriggerHook');
    }
  });

  it('the orchestration operations called only declare application/json (JSON_MEDIA, set by the tools)', () => {
    const orchestration = TOOLS.flatMap((tool) => tool.operations).filter((operation) =>
      /\/(backfills|triggers|steps|revisions)(\/|$)/.test(operation.path),
    );
    expect(orchestration.length).toBeGreaterThanOrEqual(13);
    for (const operation of orchestration) {
      const declared = contract.paths[operation.path]![operation.method.toLowerCase()] as {
        requestBody?: { content?: Record<string, unknown> };
        responses?: Record<string, { content?: Record<string, unknown> }>;
      };
      const success = Object.entries(declared.responses ?? {})
        .filter(([status]) => status.startsWith('2'))
        .flatMap(([, response]) => Object.keys(response.content ?? {}));
      for (const type of success) expect(type, `${operation.operationId}`).toBe(JSON_MEDIA);
      for (const type of Object.keys(declared.requestBody?.content ?? {})) {
        expect(type, `${operation.operationId} (body)`).toBe(JSON_MEDIA);
      }
    }
  });

  it('no tool exposes the operation that returns the VALUE of a secret', () => {
    for (const tool of TOOLS) {
      for (const operation of tool.operations) {
        expect(operation.operationId, tool.name).not.toBe('findSecretDataById');
        expect(operation.operationId, tool.name).not.toBe('findSecretById');
      }
    }
  });

  it('the descriptions are in English and long enough to guide a model', () => {
    for (const tool of TOOLS) {
      expect(tool.description.length, tool.name).toBeGreaterThan(40);
      expect(tool.description, tool.name).not.toMatch(/\b(le|la|les|des|une|est)\b/);
    }
  });

  it('no tool argument carries the VALUE of a secret: a secret name is only declared to be refused', () => {
    const refusedNames = new Set<string>(REFUSED_CONNECTION_FIELDS);
    for (const tool of TOOLS) {
      for (const [key, schema] of Object.entries(tool.inputShape)) {
        if (!isSecretKey(key) && !refusedNames.has(key)) continue;
        const parse = (schema as unknown as { safeParse: (value: unknown) => { success: boolean } })
          .safeParse;
        expect(parse('value').success, `${tool.name}.${key} accepts a value`).toBe(false);
        expect(parse(undefined).success, `${tool.name}.${key} must remain optional`).toBe(true);
      }
    }
    // `create_connection` declares each of the refused names: zod does not silently remove them.
    const create = TOOLS.find((tool) => tool.name === 'create_connection');
    expect(Object.keys(create!.inputShape)).toEqual(expect.arrayContaining([...REFUSED_CONNECTION_FIELDS]));
  });

  it('who has no secret for a connection yet is sent to the form of the console that creates one', () => {
    const texts = readFileSync(join(repoRoot, 'web/apps/console/src/i18n/locales/data.en.ts'), 'utf8');
    const form = /newTitle: '(.+)',/u.exec(texts)?.[1];
    expect(form).toBe('New connection');
    const create = TOOLS.find((tool) => tool.name === 'create_connection')!;
    expect(create.description).toContain(`"${form}"`);
    for (const field of REFUSED_CONNECTION_FIELDS) {
      const schema = create.inputShape[field] as unknown as {
        description: string;
        safeParse: (value: unknown) => { error?: { issues: { message: string }[] } };
      };
      expect(schema.description).toContain(`"${form}"`);
      expect(schema.safeParse('value').error?.issues[0]?.message).toContain(`"${form}"`);
    }
  });

  it('no tool takes the tenant as an argument: it comes from the server’s credentials', () => {
    for (const tool of TOOLS) {
      expect(Object.keys(tool.inputShape)).not.toContain('tenant');
      expect(Object.keys(tool.inputShape)).not.toContain('tenant_id');
      expect(Object.keys(tool.inputShape)).not.toContain('realm');
    }
  });

  it('the package pins the published version of the MCP SDK', () => {
    const declared = (
      JSON.parse(readFileSync(join(here, '../package.json'), 'utf8')) as {
        dependencies: Record<string, string>;
      }
    ).dependencies['@modelcontextprotocol/sdk'];
    // The SDK's `exports` map hides its own package.json: we read it by path.
    const installed = (
      JSON.parse(
        readFileSync(join(here, '../node_modules/@modelcontextprotocol/sdk/package.json'), 'utf8'),
      ) as { version: string }
    ).version;
    expect(declared).toBe(installed);
    // Exact version, never a range (repository rule: savePrefix '').
    expect(declared).toMatch(/^\d+\.\d+\.\d+$/);
  });
});
