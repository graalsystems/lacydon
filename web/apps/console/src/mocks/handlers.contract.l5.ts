// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import {
  bridgeDefaults,
  bridgePatch,
  bridgeValuesOf,
  toBridgeEditPayload,
  toBridgePayload,
} from '@/features/admin/bridges/bridge-forms';
import {
  deviceValuesOf,
  toDeviceEditPayload,
  toEdgeSitePayload,
  toEnrollmentPayload,
} from '@/features/admin/devices/device-forms';
import {
  endpointDefaults,
  INFER_EXAMPLE,
  parseInferPayload,
  toEndpointEditPayload,
  toEndpointPayload,
} from '@/features/admin/endpoints/endpoint-forms';
import {
  firewallDefaults,
  firewallValuesOf,
  toFirewallRuleEditPayload,
  toFirewallRulePayload,
} from '@/features/admin/firewall/firewall-forms';
import {
  infrastructureDefaults,
  infrastructureValuesOf,
  toInfrastructureEditPayload,
  toInfrastructurePayload,
} from '@/features/admin/infrastructures/infrastructure-forms';
import {
  runtimeDefaults,
  toRuntimePayload,
  toVersionPayload,
  versionDefaults,
} from '@/features/admin/runtimes/runtime-forms';
import {
  streamDefaults,
  streamValuesOf,
  toStreamEditPayload,
  toStreamPayload,
} from '@/features/admin/streams/stream-forms';
import {
  ticketDefaults,
  toQuotaTicketPayload,
  toTicketEditPayload,
  toTicketPayload,
} from '@/features/admin/tickets/ticket-forms';
import {
  toWorkspaceEditPayload,
  toWorkspacePayload,
  workspaceDefaults,
} from '@/features/admin/workspaces/workspace-forms';
import { adminDb } from './admin-db';
import { EDGE_RUN_DELIVERED, EDGE_RUN_EXPIRED, INSTANCE_TYPES } from './db';

/**
 * Contract test cases for lot **L5** (`handlers.contract.test.ts` adds them to `CASES`):
 * each handler of `admin-handlers.ts` and `workloads-handlers.ts`, with request bodies
 * produced by the SAME encoders as the screens (forms of the lot) — what the console sends
 * is validated against the contract, not a shape written by hand for the test.
 */
export type L5Case = {
  name: string;
  method: 'GET' | 'POST' | 'PATCH' | 'DELETE';
  path: string;
  query?: string;
  body?: unknown;
  contentType?: string;
  accept?: string;
  parts?: { name: string; filename: string; type: string; content: string }[];
  tenant?: string;
  status: number;
};

const vnd = (resource: string) => `application/vnd.graal.systems.v1.${resource}+json`;
const PATCH = 'application/json-patch+json';
const PROJECT = '/projects/prj_conso';

/** Form catalogs, as the screens build them from the mock. */
const CATALOGS = {
  instanceTypes: INSTANCE_TYPES.map((type) => ({ value: type.id, label: type.id })),
  infrastructures: [{ value: 'inf_graal_run', label: 'graal-run' }],
  models: [{ value: 'mdl_conso_temperature@mv_conso_2', label: 'conso-temperature · v2' }],
};

export function l5Cases(): L5Case[] {
  const quota = adminDb.quota('runs.cpu.max')!;
  const rule = adminDb.firewallRule('fw_vpn_astreinte')!;
  const device = adminDb.device('dev_substation_nantes')!;
  const ticket = adminDb.ticket('tkt_quota_cpu')!;
  const infrastructure = adminDb.infrastructure('energie-demo', 'inf_graal_run')!;
  const bridge = adminDb.bridge('brg_yarn_cdh_nantes')!;
  const stream = {
    id: 'str_measures_desks',
    name: 'substation-measurements',
    description: 'x',
  };
  const streamCatalogs = {
    instanceTypes: [{ value: 'Standard_Development_D2_v1', label: 'D2' }],
    infrastructures: [{ value: 'inf_graal_run', label: 'graal-run' }],
    identities: [{ value: 'idn_agent_mcp', label: 'agent-mcp' }],
  };
  return [
    // --- quotas and capacity -----------------------------------------------------------
    { name: 'L5 quotas', method: 'GET', path: '/quotas', status: 200 },
    { name: 'L5 quota', method: 'GET', path: '/quotas/runs.cpu.max', status: 200 },
    { name: 'L5 quota unknown', method: 'GET', path: '/quotas/UNKNOWN', status: 404 },
    { name: 'L5 tenant capacity', method: 'GET', path: '/capacity', status: 200 },
    // --- usage and costs -----------------------------------------------------------------
    { name: 'L5 tenant usage', method: 'GET', path: '/usages', query: 'for=tenant', status: 200 },
    {
      name: 'L5 project usage',
      method: 'GET',
      path: '/usages',
      query: 'for=project&project=prj_conso&from=2026-08-01T00:00:00.000Z&to=2026-09-30T23:59:59.000Z',
      status: 200,
    },
    { name: 'L5 tenant costs', method: 'GET', path: '/costs', query: 'for=tenant', status: 200 },
    {
      name: 'L5 costs of a project',
      method: 'GET',
      path: '/costs',
      query: 'for=project&project=prj_conso',
      status: 200,
    },
    // F8.12: the costs of all projects in one call, with the "no project" row.
    {
      name: 'L5 costs per project',
      method: 'GET',
      path: '/costs/projects',
      query: 'from=2026-08-01T00:00:00.000Z&to=2026-09-30T23:59:59.000Z',
      status: 200,
    },
    {
      name: 'L5 costs per project, unreadable date',
      method: 'GET',
      path: '/costs/projects',
      query: 'from=hier',
      status: 400,
    },
    // ADR 0089 (workstream 5): the "Subscription" page of a self-hosted installation.
    {
      name: 'ADR 0089 per-vCPU subscription',
      method: 'GET',
      path: '/subscription-usage',
      query: 'from=2026-08-01T00:00:00.000Z&to=2026-09-30T23:59:59.000Z',
      status: 200,
    },
    {
      name: 'ADR 0089 per-vCPU subscription, unreadable date',
      method: 'GET',
      path: '/subscription-usage',
      query: 'to=tomorrow',
      status: 400,
    },
    // --- tickets ------------------------------------------------------------------------
    { name: 'L5 tickets', method: 'GET', path: '/tickets', status: 200 },
    {
      name: 'L5 open an incident',
      method: 'POST',
      path: '/tickets',
      body: toTicketPayload({
        ...ticketDefaults(),
        title: 'Run stuck in the queue',
        description: 'Since 9 am.',
        severity: 'p3_critical',
        resourceType: 'job',
        resourceId: 'job_8f2c',
      }),
      contentType: vnd('ticket'),
      status: 201,
    },
    {
      name: 'L5 request a quota',
      method: 'POST',
      path: '/tickets',
      body: toQuotaTicketPayload(quota, { newValue: 96, reason: 'Monday consolidation.' }, 'Raise the quota'),
      contentType: vnd('ticket'),
      status: 201,
    },
    { name: 'L5 ticket', method: 'GET', path: '/tickets/tkt_quota_cpu', status: 200 },
    {
      name: 'L5 close a ticket',
      method: 'PATCH',
      path: '/tickets/tkt_quota_cpu',
      body: [{ op: 'replace', path: '/status', value: 'CLOSED' }],
      contentType: PATCH,
      status: 200,
    },
    {
      name: 'L5 rename a ticket',
      method: 'PATCH',
      path: '/tickets/tkt_quota_cpu',
      body: toJsonPatch(
        ticket,
        toTicketEditPayload(ticket as unknown as Record<string, unknown>, {
          title: 'Raise the vCPU quota to 128',
          description: ticket.description,
        }),
      ),
      contentType: PATCH,
      status: 200,
    },
    { name: 'L5 delete a ticket', method: 'DELETE', path: '/tickets/tkt_run_bloque', status: 202 },
    // --- pare-feu -----------------------------------------------------------------------
    { name: 'L5 firewall rules', method: 'GET', path: '/firewall/rules', status: 200 },
    {
      name: 'L5 create a rule',
      method: 'POST',
      path: '/firewall/rules',
      body: toFirewallRulePayload({
        ...firewallDefaults(),
        address: '203.0.113.0/24',
        description: 'Agence',
      }),
      contentType: vnd('firewall.rule'),
      status: 201,
    },
    {
      name: 'L5 check an allowed address',
      method: 'GET',
      path: '/firewall/rules/check/10.12.4.2',
      status: 200,
    },
    { name: 'L5 rule', method: 'GET', path: '/firewall/rules/fw_vpn_astreinte', status: 200 },
    {
      name: 'L5 edit a rule',
      method: 'PATCH',
      path: '/firewall/rules/fw_vpn_astreinte',
      body: toJsonPatch(
        rule,
        toFirewallRuleEditPayload(rule as unknown as Record<string, unknown>, {
          ...firewallValuesOf(rule),
          ports: '443,8443',
        }),
      ),
      contentType: PATCH,
      status: 200,
    },
    {
      name: 'L5 delete a rule',
      method: 'DELETE',
      path: '/firewall/rules/fw_bureaux_nantes',
      status: 202,
    },
    // --- runtimes -------------------------------------------------------------------------
    { name: 'L5 runtimes', method: 'GET', path: '/runtimes', status: 200 },
    {
      name: 'L5 create a runtime',
      method: 'POST',
      path: '/runtimes',
      body: toRuntimePayload({
        ...runtimeDefaults('prj_meteo'),
        name: 'Pandas 3',
        technicalName: 'pandas-3',
      }),
      contentType: vnd('runtime'),
      status: 201,
    },
    {
      name: 'L5 runtime de l’organisation (ADR 0097)',
      method: 'GET',
      path: '/runtimes/rtm_pandas',
      status: 200,
    },
    {
      name: 'L5 create a pinned version (ADR 0097)',
      method: 'POST',
      path: '/runtimes/rtm_pandas/versions',
      body: toVersionPayload({
        ...versionDefaults(),
        name: '2.0',
        technicalName: 'v2',
        dependencies: 'pandas==2.2.3\ntabulate==0.9.0',
      }),
      contentType: vnd('runtimeversion'),
      status: 201,
    },
    {
      name: 'L5 built version: pinned image (ADR 0097)',
      method: 'GET',
      path: '/runtimes/rtm_pandas/versions/rtv_pandas_1',
      status: 200,
    },
    {
      name: 'L5 build a version on an infrastructure (ADR 0097)',
      method: 'PATCH',
      path: '/runtimes/rtm_pandas/builds',
      query: 'version_id=rtv_pandas_1&infrastructure_id=inf_graal_run',
      status: 200,
    },
    {
      name: 'L5 successful build: results (ADR 0097)',
      method: 'GET',
      path: '/runtimes/rtm_pandas/builds/bld_pandas_1',
      status: 200,
    },
    { name: 'L5 runtime', method: 'GET', path: '/runtimes/rtm_python', status: 200 },
    { name: 'L5 delete a runtime', method: 'DELETE', path: '/runtimes/rtm_bash', status: 202 },
    { name: 'L5 versions d’un runtime', method: 'GET', path: '/runtimes/rtm_python/versions', status: 200 },
    {
      name: 'L5 version d’un runtime',
      method: 'GET',
      path: '/runtimes/rtm_python/versions/rtv_python_311',
      status: 200,
    },
    {
      name: 'L5 dependencies of a version',
      method: 'GET',
      path: '/runtimes/rtm_python/versions/rtv_python_311/dependencies',
      status: 200,
    },
    { name: 'L5 constructions', method: 'GET', path: '/runtimes/rtm_python/builds', status: 200 },
    { name: 'L5 construction', method: 'GET', path: '/runtimes/rtm_python/builds/bld_python_1', status: 200 },
    {
      name: 'L5 log of a build',
      method: 'GET',
      path: '/runtimes/rtm_python/builds/bld_python_1/logs',
      status: 200,
    },
    // --- infrastructures and instance types -------------------------------------------------
    {
      name: 'L5 create an infrastructure',
      method: 'POST',
      path: '/infrastructures',
      body: toInfrastructurePayload(
        { ...infrastructureDefaults(INSTANCE_TYPES), name: 'graal-run-batch', location: 'fr-par' },
        INSTANCE_TYPES,
      ),
      contentType: vnd('infrastructure'),
      status: 201,
    },
    { name: 'L5 infrastructure', method: 'GET', path: '/infrastructures/inf_graal_run', status: 200 },
    {
      name: 'L5 edit an infrastructure',
      method: 'PATCH',
      path: '/infrastructures/inf_graal_run',
      body: toJsonPatch(
        infrastructure,
        toInfrastructureEditPayload(
          infrastructure as unknown as Record<string, unknown>,
          { ...infrastructureValuesOf(infrastructure, INSTANCE_TYPES), location: 'fr-par-2' },
          INSTANCE_TYPES,
        ),
      ),
      contentType: PATCH,
      status: 200,
    },
    {
      name: 'L5 delete an infrastructure',
      method: 'DELETE',
      path: '/infrastructures/inf_graal_run',
      status: 202,
    },
    {
      name: 'L5 capacity of an infrastructure',
      method: 'GET',
      path: '/infrastructures/inf_graal_run/capacity',
      status: 200,
    },
    {
      name: 'L5 services of an infrastructure',
      method: 'GET',
      path: '/infrastructures/inf_graal_run/services',
      status: 200,
    },
    {
      name: 'L5 public addresses',
      method: 'GET',
      path: '/infrastructures/inf_graal_run/public-ips',
      accept: 'application/json',
      status: 200,
    },
    {
      name: 'L5 create an infrastructure by kubeconfig, in a namespace',
      method: 'POST',
      path: '/infrastructures',
      body: toInfrastructurePayload(
        {
          ...infrastructureDefaults(INSTANCE_TYPES),
          name: 'cluster-client',
          mode: 'kubeconfig',
          kubeconfig: 'apiVersion: v1\nclusters:\n- cluster:\n    server: https://api.client.fr:6443\n',
          context: 'prod',
          namespace: 'graal-runs',
        },
        INSTANCE_TYPES,
      ),
      contentType: vnd('infrastructure'),
      status: 201,
    },
    {
      name: 'L5 namespace of an infrastructure',
      method: 'PATCH',
      path: '/infrastructures/inf_graal_run',
      body: toJsonPatch(
        infrastructure,
        toInfrastructureEditPayload(
          infrastructure as unknown as Record<string, unknown>,
          { ...infrastructureValuesOf(infrastructure, INSTANCE_TYPES), namespace: 'graal-batch' },
          INSTANCE_TYPES,
        ),
      ),
      contentType: PATCH,
      status: 200,
    },
    {
      name: 'L5 check the permissions of an infrastructure (ready)',
      method: 'POST',
      path: '/infrastructures/inf_graal_run/check',
      accept: 'application/json',
      status: 200,
    },
    {
      name: 'L5 check the permissions of an infrastructure (incomplete)',
      method: 'POST',
      path: '/infrastructures/inf_graal_run_gpu/check',
      accept: 'application/json',
      tenant: 'graal-admin',
      status: 200,
    },
    { name: 'L5 type d’instance', method: 'GET', path: '/instance-types/Standard_GPU_N8_v1', status: 200 },
    // --- devices and enrollments ------------------------------------------------------------
    { name: 'L5 devices', method: 'GET', path: '/devices', query: 'page=0&size=20', status: 200 },
    { name: 'L5 device', method: 'GET', path: '/devices/dev_substation_nantes', status: 200 },
    {
      name: 'L5 edit a device',
      method: 'PATCH',
      path: '/devices/dev_substation_nantes',
      body: toJsonPatch(
        device,
        toDeviceEditPayload(device as unknown as Record<string, unknown>, {
          ...deviceValuesOf(device),
          location: 'Nantes-Est',
        }),
      ),
      contentType: PATCH,
      status: 200,
    },
    {
      name: 'L5 delete a device',
      method: 'DELETE',
      path: '/devices/dev_desk_source_angers',
      status: 202,
    },
    { name: 'L5 enrollments', method: 'GET', path: '/enrollments', query: 'page=0&size=100', status: 200 },
    {
      name: 'L5 enroll a device',
      method: 'POST',
      path: '/enrollments',
      body: toEnrollmentPayload({ description: 'Cholet substation' }),
      contentType: vnd('enrollment'),
      status: 201,
    },
    // --- edge, agent mode (ADR 0085, lot E4) ------------------------------------------------
    // `online` (parameter of `findDevices`) and `JobRun.delivery`: in the contract since lot E1 (2026-10-19).
    {
      name: 'L5 online devices',
      method: 'GET',
      path: '/devices',
      query: 'page=0&size=200&online=true',
      status: 200,
    },
    {
      name: 'L5 add an edge site (code and command returned once)',
      method: 'POST',
      path: '/enrollments',
      body: toEdgeSitePayload({ name: 'Poste source de Saumur', location: 'Saumur, armoire A' }),
      contentType: vnd('enrollment'),
      status: 201,
    },
    {
      name: 'L5 mark a device as trusted',
      method: 'PATCH',
      path: '/devices/dev_substation_nantes',
      body: toJsonPatch(device, { ...device, trusted: true }),
      contentType: PATCH,
      status: 200,
    },
    {
      name: 'L5 run delivered to an edge site',
      method: 'GET',
      path: `/jobs/${EDGE_RUN_DELIVERED.job_id}/runs/${EDGE_RUN_DELIVERED.id}`,
      status: 200,
    },
    {
      name: 'L5 run expired on an edge site',
      method: 'GET',
      path: `/jobs/${EDGE_RUN_EXPIRED.job_id}/runs/${EDGE_RUN_EXPIRED.id}`,
      status: 200,
    },
    { name: 'L5 enrollment', method: 'GET', path: '/enrollments/enr_desk_source_cholet', status: 200 },
    {
      name: 'L5 revoke an enrollment',
      method: 'DELETE',
      path: '/enrollments/enr_desk_source_cholet',
      status: 202,
    },
    // --- bridges ----------------------------------------------------------------------------
    { name: 'L5 bridges', method: 'GET', path: '/bridges', query: 'page=0&size=20', status: 200 },
    {
      name: 'L5 create a bridge',
      method: 'POST',
      path: '/bridges',
      body: toBridgePayload({
        ...bridgeDefaults(),
        projectId: 'prj_conso',
        identityId: 'idn_agent_mcp',
        infrastructureId: 'inf_graal_run',
        bucket: 'energie-demo',
        mode: 'local',
        s3Endpoint: 'https://s3.energie.example',
      }),
      contentType: vnd('bridge'),
      status: 201,
    },
    {
      name: 'L5 create a yarn bridge without metadata',
      method: 'POST',
      path: '/bridges',
      body: { type: 'yarn', metadata: { project_id: 'prj_conso' } },
      contentType: vnd('bridge'),
      status: 400,
    },
    {
      name: 'L5 edit a bridge',
      method: 'PATCH',
      path: '/bridges/brg_yarn_cdh_nantes',
      body: bridgePatch(
        bridge,
        toJsonPatch(
          bridge,
          toBridgeEditPayload(bridge, {
            ...bridgeValuesOf(bridge),
            mode: 'local',
            instanceType: 'Standard_General_D4_v1',
          }),
        ),
      ),
      contentType: PATCH,
      status: 200,
    },
    { name: 'L5 bridge', method: 'GET', path: '/bridges/brg_yarn_cdh_nantes', status: 200 },
    { name: 'L5 delete a bridge', method: 'DELETE', path: '/bridges/brg_yarn_cdh_nantes', status: 202 },
    // --- streams ----------------------------------------------------------------------------
    { name: 'L5 streams', method: 'GET', path: '/streams', status: 200 },
    {
      name: 'L5 create a managed Kafka stream',
      method: 'POST',
      path: '/streams',
      body: toStreamPayload({
        ...streamDefaults(streamCatalogs),
        name: 'readings-counters',
        conf: 'log.retention.hours=24',
      }),
      contentType: vnd('stream'),
      status: 201,
    },
    {
      name: 'L5 create a managed Pulsar stream',
      method: 'POST',
      path: '/streams',
      body: toStreamPayload({ ...streamDefaults(streamCatalogs), name: 'events', engine: 'pulsar' }),
      contentType: vnd('stream'),
      status: 201,
    },
    {
      name: 'L5 create an external stream',
      method: 'POST',
      path: '/streams',
      body: toStreamPayload({
        ...streamDefaults(streamCatalogs),
        name: 'upstream',
        engine: 'external',
        username: 'reader',
      }),
      contentType: vnd('stream'),
      status: 201,
    },
    {
      // Measured on dev on 2026-10-19: without an identity, 400 MISSING_PARAMETER on `identity_id`.
      name: 'L5 stream without identity',
      method: 'POST',
      path: '/streams',
      body: toStreamPayload({ ...streamDefaults(streamCatalogs), name: 'without-identity', identity: '' }),
      contentType: vnd('stream'),
      status: 400,
    },
    {
      name: 'L5 external stream without identity',
      method: 'POST',
      path: '/streams',
      body: toStreamPayload({
        ...streamDefaults(streamCatalogs),
        name: 'upstream-without',
        engine: 'external',
        identity: '',
      }),
      contentType: vnd('stream'),
      status: 400,
    },
    {
      name: 'L5 stream: reserved configuration key',
      method: 'POST',
      path: '/streams',
      body: toStreamPayload({
        ...streamDefaults(streamCatalogs),
        name: 'refuse',
        conf: 'listeners=PLAINTEXT://:9092',
      }),
      contentType: vnd('stream'),
      status: 400,
    },
    { name: 'L5 stream', method: 'GET', path: '/streams/str_measures_desks', status: 200 },
    // --- stream explorer (read-only) --------------------------------------------------------
    {
      name: 'L5 explore a stream: the topics',
      method: 'POST',
      path: '/streams/str_measures_desks/inspect',
      body: {},
      contentType: 'application/json',
      status: 200,
    },
    {
      name: 'L5 explore a topic: partitions and messages',
      method: 'POST',
      path: '/streams/str_measures_desks/inspect',
      body: { topic: 'measurements.substations', limit: 20 },
      contentType: 'application/json',
      status: 200,
    },
    {
      name: 'L5 explore a stream, limit out of bounds',
      method: 'POST',
      path: '/streams/str_measures_desks/inspect',
      body: { limit: 500 },
      contentType: 'application/json',
      status: 400,
    },
    {
      name: 'L5 explore an external stream',
      method: 'POST',
      path: '/streams/str_alerts_reseau/inspect',
      body: {},
      contentType: 'application/json',
      status: 501,
    },
    {
      name: 'L5 explore an unknown stream',
      method: 'POST',
      path: '/streams/str_unknown/inspect',
      body: {},
      contentType: 'application/json',
      status: 404,
    },
    {
      name: 'L5 edit a stream',
      method: 'PATCH',
      path: '/streams/str_measures_desks',
      body: toJsonPatch(
        stream,
        toStreamEditPayload(stream, { ...streamValuesOf(stream), description: 'Per-minute measurements.' }),
      ),
      contentType: PATCH,
      status: 200,
    },
    { name: 'L5 delete a stream', method: 'DELETE', path: '/streams/str_alerts_reseau', status: 202 },
    // --- workspaces --------------------------------------------------------------------------
    {
      name: 'L5 workspaces',
      method: 'GET',
      path: '/workspaces',
      query: 'page=0&size=100',
      status: 200,
    },
    {
      name: 'L5 create a Jupyter',
      method: 'POST',
      path: '/workspaces',
      body: toWorkspacePayload({ ...workspaceDefaults('jupyter', CATALOGS), name: 'jupyter-trial' }),
      contentType: vnd('workspace'),
      status: 201,
    },
    {
      name: 'L5 SAS Studio not delivered yet',
      method: 'POST',
      path: '/workspaces',
      body: toWorkspacePayload({ ...workspaceDefaults('sas-studio', CATALOGS), name: 'sas-trial' }),
      contentType: vnd('workspace'),
      status: 501,
    },
    { name: 'L5 workspace', method: 'GET', path: '/workspaces/wks-jupyter-conso', status: 200 },
    {
      name: 'L5 rename a workspace',
      method: 'PATCH',
      path: '/workspaces/wks-jupyter-conso',
      body: [{ op: 'replace', path: '/description', value: 'Exploration.' }],
      contentType: PATCH,
      status: 200,
    },
    {
      name: 'L5 definition of a workspace',
      method: 'PATCH',
      path: '/workspaces/wks-vscode-pipelines',
      body: toJsonPatch(
        { name: 'vscode-pipelines', description: 'x' },
        toWorkspaceEditPayload(
          { name: 'vscode-pipelines', description: 'x' },
          { name: 'vscode-jobs', description: 'x' },
        ),
      ),
      contentType: PATCH,
      status: 200,
    },
    { name: 'L5 delete a workspace', method: 'DELETE', path: '/workspaces/wks-jupyter-meteo', status: 202 },
    {
      name: 'L5 upload into a workspace',
      method: 'POST',
      path: '/workspaces/wks-jupyter-conso/files',
      query: 'path=/carnets',
      parts: [{ name: 'filename', filename: 'analysis.ipynb', type: 'application/json', content: '{}' }],
      status: 201,
    },
    {
      name: 'L5 log of a workspace',
      method: 'GET',
      path: '/workspaces/wks-jupyter-conso/logs',
      status: 200,
    },
    // --- serving endpoints ------------------------------------------------------------------
    {
      name: 'L5 endpoints',
      method: 'GET',
      path: `${PROJECT}/endpoints`,
      query: 'page=0&size=20',
      status: 200,
    },
    {
      name: 'L5 create an endpoint',
      method: 'POST',
      path: `${PROJECT}/endpoints`,
      body: toEndpointPayload({
        ...endpointDefaults(CATALOGS),
        name: 'peak-forecast',
        model: 'mdl_conso_temperature@mv_conso_2',
        infrastructure: 'inf_graal_run',
      }),
      contentType: vnd('endpoint'),
      status: 201,
    },
    { name: 'L5 endpoint', method: 'GET', path: `${PROJECT}/endpoints/ept_prevision_conso`, status: 200 },
    {
      name: 'L5 definition of an endpoint',
      method: 'PATCH',
      path: `${PROJECT}/endpoints/ept_prevision_conso`,
      body: toJsonPatch(
        { replicas: 1, description: 'x' },
        toEndpointEditPayload({ replicas: 1, description: 'x' }, { replicas: 0, description: 'x' }),
      ),
      contentType: PATCH,
      status: 200,
    },
    {
      name: 'L5 delete an endpoint',
      method: 'DELETE',
      path: `${PROJECT}/endpoints/ept_prevision_conso`,
      status: 202,
    },
    {
      name: 'L5 journal d’un endpoint',
      method: 'GET',
      path: `${PROJECT}/endpoints/ept_prevision_conso/logs`,
      status: 200,
    },
    {
      name: 'L5 tester un endpoint',
      method: 'POST',
      path: `${PROJECT}/endpoints/ept_prevision_conso/proxy/infer`,
      body: (parseInferPayload(INFER_EXAMPLE) as { payload: unknown }).payload,
      contentType: 'application/json',
      accept: 'application/json',
      status: 200,
    },
  ];
}

/** Deviations OF THE CONTRACT encountered by lot L5 (same rules as `CONTRACT_DEFECTS`). */
export const L5_CONTRACT_DEFECTS: Record<string, { proof: string; symptom: string }> = {
  'L5 create a yarn bridge without metadata': {
    proof:
      'BridgeManager#checkYarnBridge throws INVALID_DEFINITION (Error body, error media type) — merged.yaml ' +
      'declares the 400 of createBridge without content',
    symptom: 'not declared (no body)',
  },
  'L5 tenant usage': {
    proof:
      'Usage.java: `private Map<String, String> dimensions` — merged.yaml declares `dimensions: {type: string, ' +
      'additionalProperties: {type: string}}` (an object, typed as string by the generator)',
    symptom: '$[0].dimensions: string expected, got object',
  },
  'L5 project usage': {
    proof:
      'Usage.java: `private Map<String, String> dimensions` — merged.yaml declares `dimensions: {type: string, ' +
      'additionalProperties: {type: string}}` (an object, typed as string by the generator)',
    symptom: '$[0].dimensions: string expected, got object',
  },
};
