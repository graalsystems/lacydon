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
 * Cas du test de contrat pour le lot **L5** (`handlers.contract.test.ts` les ajoute à `CASES`) :
 * chaque handler de `admin-handlers.ts` et `workloads-handlers.ts`, avec des corps de requête
 * produits par les MÊMES encodeurs que les écrans (formulaires du lot) — ce que la console envoie
 * est validé contre le contrat, pas une forme écrite à la main pour le test.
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

/** Catalogues des formulaires, tels que les écrans les construisent depuis le mock. */
const CATALOGS = {
  instanceTypes: INSTANCE_TYPES.map((type) => ({ value: type.id, label: type.id })),
  infrastructures: [{ value: 'inf_graal_run', label: 'graal-run' }],
  models: [{ value: 'mdl_conso_temperature@mv_conso_2', label: 'conso-temperature · v2' }],
};

export function l5Cases(): L5Case[] {
  const quota = adminDb.quota('runs.cpu.max')!;
  const rule = adminDb.firewallRule('fw_vpn_astreinte')!;
  const device = adminDb.device('dev_poste_source_nantes')!;
  const ticket = adminDb.ticket('tkt_quota_cpu')!;
  const infrastructure = adminDb.infrastructure('energie-demo', 'inf_graal_run')!;
  const bridge = adminDb.bridge('brg_yarn_cdh_nantes')!;
  const stream = {
    id: 'str_mesures_postes',
    name: 'mesures-postes-sources',
    description: 'x',
  };
  const streamCatalogs = {
    instanceTypes: [{ value: 'Standard_Development_D2_v1', label: 'D2' }],
    infrastructures: [{ value: 'inf_graal_run', label: 'graal-run' }],
    identities: [{ value: 'idn_agent_mcp', label: 'agent-mcp' }],
  };
  return [
    // --- quotas et capacité ------------------------------------------------------------
    { name: 'L5 quotas', method: 'GET', path: '/quotas', status: 200 },
    { name: 'L5 quota', method: 'GET', path: '/quotas/runs.cpu.max', status: 200 },
    { name: 'L5 quota inconnu', method: 'GET', path: '/quotas/INCONNU', status: 404 },
    { name: 'L5 capacité du tenant', method: 'GET', path: '/capacity', status: 200 },
    // --- usage et coûts ------------------------------------------------------------------
    { name: 'L5 usages du tenant', method: 'GET', path: '/usages', query: 'for=tenant', status: 200 },
    {
      name: 'L5 usages d’un projet',
      method: 'GET',
      path: '/usages',
      query: 'for=project&project=prj_conso&from=2026-08-01T00:00:00.000Z&to=2026-09-30T23:59:59.000Z',
      status: 200,
    },
    { name: 'L5 coûts du tenant', method: 'GET', path: '/costs', query: 'for=tenant', status: 200 },
    {
      name: 'L5 coûts d’un projet',
      method: 'GET',
      path: '/costs',
      query: 'for=project&project=prj_conso',
      status: 200,
    },
    // F8.12 : les coûts de tous les projets en un appel, avec la ligne « sans projet ».
    {
      name: 'L5 coûts par projet',
      method: 'GET',
      path: '/costs/projects',
      query: 'from=2026-08-01T00:00:00.000Z&to=2026-09-30T23:59:59.000Z',
      status: 200,
    },
    {
      name: 'L5 coûts par projet, date illisible',
      method: 'GET',
      path: '/costs/projects',
      query: 'from=hier',
      status: 400,
    },
    // ADR 0089 (chantier 5) : la page « Abonnement » d'une installation self-hosted.
    {
      name: 'ADR 0089 abonnement au vCPU',
      method: 'GET',
      path: '/subscription-usage',
      query: 'from=2026-08-01T00:00:00.000Z&to=2026-09-30T23:59:59.000Z',
      status: 200,
    },
    {
      name: 'ADR 0089 abonnement au vCPU, date illisible',
      method: 'GET',
      path: '/subscription-usage',
      query: 'to=demain',
      status: 400,
    },
    // --- tickets ------------------------------------------------------------------------
    { name: 'L5 tickets', method: 'GET', path: '/tickets', status: 200 },
    {
      name: 'L5 ouvrir un incident',
      method: 'POST',
      path: '/tickets',
      body: toTicketPayload({
        ...ticketDefaults(),
        title: 'Run bloqué en file',
        description: 'Depuis 9 h.',
        severity: 'p3_critical',
        resourceType: 'job',
        resourceId: 'job_8f2c',
      }),
      contentType: vnd('ticket'),
      status: 201,
    },
    {
      name: 'L5 demander un quota',
      method: 'POST',
      path: '/tickets',
      body: toQuotaTicketPayload(
        quota,
        { newValue: 96, reason: 'Consolidation du lundi.' },
        'Relever le quota',
      ),
      contentType: vnd('ticket'),
      status: 201,
    },
    { name: 'L5 ticket', method: 'GET', path: '/tickets/tkt_quota_cpu', status: 200 },
    {
      name: 'L5 clore un ticket',
      method: 'PATCH',
      path: '/tickets/tkt_quota_cpu',
      body: [{ op: 'replace', path: '/status', value: 'CLOSED' }],
      contentType: PATCH,
      status: 200,
    },
    {
      name: 'L5 renommer un ticket',
      method: 'PATCH',
      path: '/tickets/tkt_quota_cpu',
      body: toJsonPatch(
        ticket,
        toTicketEditPayload(ticket as unknown as Record<string, unknown>, {
          title: 'Relever le quota de vCPU à 128',
          description: ticket.description,
        }),
      ),
      contentType: PATCH,
      status: 200,
    },
    { name: 'L5 supprimer un ticket', method: 'DELETE', path: '/tickets/tkt_run_bloque', status: 202 },
    // --- pare-feu -----------------------------------------------------------------------
    { name: 'L5 règles de pare-feu', method: 'GET', path: '/firewall/rules', status: 200 },
    {
      name: 'L5 créer une règle',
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
      name: 'L5 vérifier une adresse autorisée',
      method: 'GET',
      path: '/firewall/rules/check/10.12.4.2',
      status: 200,
    },
    { name: 'L5 règle', method: 'GET', path: '/firewall/rules/fw_vpn_astreinte', status: 200 },
    {
      name: 'L5 modifier une règle',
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
      name: 'L5 supprimer une règle',
      method: 'DELETE',
      path: '/firewall/rules/fw_bureaux_nantes',
      status: 202,
    },
    // --- runtimes -------------------------------------------------------------------------
    { name: 'L5 runtimes', method: 'GET', path: '/runtimes', status: 200 },
    {
      name: 'L5 créer un runtime',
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
      name: 'L5 créer une version épinglée (ADR 0097)',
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
      name: 'L5 version construite : image épinglée (ADR 0097)',
      method: 'GET',
      path: '/runtimes/rtm_pandas/versions/rtv_pandas_1',
      status: 200,
    },
    {
      name: 'L5 construire une version sur une infrastructure (ADR 0097)',
      method: 'PATCH',
      path: '/runtimes/rtm_pandas/builds',
      query: 'version_id=rtv_pandas_1&infrastructure_id=inf_graal_run',
      status: 200,
    },
    {
      name: 'L5 construction réussie : résultats (ADR 0097)',
      method: 'GET',
      path: '/runtimes/rtm_pandas/builds/bld_pandas_1',
      status: 200,
    },
    { name: 'L5 runtime', method: 'GET', path: '/runtimes/rtm_python', status: 200 },
    { name: 'L5 supprimer un runtime', method: 'DELETE', path: '/runtimes/rtm_bash', status: 202 },
    { name: 'L5 versions d’un runtime', method: 'GET', path: '/runtimes/rtm_python/versions', status: 200 },
    {
      name: 'L5 version d’un runtime',
      method: 'GET',
      path: '/runtimes/rtm_python/versions/rtv_python_311',
      status: 200,
    },
    {
      name: 'L5 dépendances d’une version',
      method: 'GET',
      path: '/runtimes/rtm_python/versions/rtv_python_311/dependencies',
      status: 200,
    },
    { name: 'L5 constructions', method: 'GET', path: '/runtimes/rtm_python/builds', status: 200 },
    { name: 'L5 construction', method: 'GET', path: '/runtimes/rtm_python/builds/bld_python_1', status: 200 },
    {
      name: 'L5 journal d’une construction',
      method: 'GET',
      path: '/runtimes/rtm_python/builds/bld_python_1/logs',
      status: 200,
    },
    // --- infrastructures et types d'instance ------------------------------------------------
    {
      name: 'L5 créer une infrastructure',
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
      name: 'L5 modifier une infrastructure',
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
      name: 'L5 supprimer une infrastructure',
      method: 'DELETE',
      path: '/infrastructures/inf_graal_run',
      status: 202,
    },
    {
      name: 'L5 capacité d’une infrastructure',
      method: 'GET',
      path: '/infrastructures/inf_graal_run/capacity',
      status: 200,
    },
    {
      name: 'L5 services d’une infrastructure',
      method: 'GET',
      path: '/infrastructures/inf_graal_run/services',
      status: 200,
    },
    {
      name: 'L5 adresses publiques',
      method: 'GET',
      path: '/infrastructures/inf_graal_run/public-ips',
      accept: 'application/json',
      status: 200,
    },
    {
      name: 'L5 créer une infrastructure par kubeconfig, dans un namespace',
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
      name: 'L5 namespace d’une infrastructure',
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
      name: 'L5 vérifier les droits d’une infrastructure (prête)',
      method: 'POST',
      path: '/infrastructures/inf_graal_run/check',
      accept: 'application/json',
      status: 200,
    },
    {
      name: 'L5 vérifier les droits d’une infrastructure (incomplète)',
      method: 'POST',
      path: '/infrastructures/inf_graal_run_gpu/check',
      accept: 'application/json',
      tenant: 'graal-admin',
      status: 200,
    },
    { name: 'L5 type d’instance', method: 'GET', path: '/instance-types/Standard_GPU_N8_v1', status: 200 },
    // --- appareils et enrôlements ----------------------------------------------------------
    { name: 'L5 appareils', method: 'GET', path: '/devices', query: 'page=0&size=20', status: 200 },
    { name: 'L5 appareil', method: 'GET', path: '/devices/dev_poste_source_nantes', status: 200 },
    {
      name: 'L5 modifier un appareil',
      method: 'PATCH',
      path: '/devices/dev_poste_source_nantes',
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
      name: 'L5 supprimer un appareil',
      method: 'DELETE',
      path: '/devices/dev_poste_source_angers',
      status: 202,
    },
    { name: 'L5 enrôlements', method: 'GET', path: '/enrollments', query: 'page=0&size=100', status: 200 },
    {
      name: 'L5 enrôler un appareil',
      method: 'POST',
      path: '/enrollments',
      body: toEnrollmentPayload({ description: 'Poste source de Cholet' }),
      contentType: vnd('enrollment'),
      status: 201,
    },
    // --- edge, mode agent (ADR 0085, lot E4) ------------------------------------------------
    // `online` (paramètre de `findDevices`) et `JobRun.delivery` : au contrat depuis le lot E1 (2026-10-19).
    {
      name: 'L5 appareils en ligne',
      method: 'GET',
      path: '/devices',
      query: 'page=0&size=200&online=true',
      status: 200,
    },
    {
      name: 'L5 ajouter un site edge (code et commande rendus une fois)',
      method: 'POST',
      path: '/enrollments',
      body: toEdgeSitePayload({ name: 'Poste source de Saumur', location: 'Saumur, armoire A' }),
      contentType: vnd('enrollment'),
      status: 201,
    },
    {
      name: 'L5 marquer un appareil fiable',
      method: 'PATCH',
      path: '/devices/dev_poste_source_nantes',
      body: toJsonPatch(device, { ...device, trusted: true }),
      contentType: PATCH,
      status: 200,
    },
    {
      name: 'L5 run livré sur un site edge',
      method: 'GET',
      path: `/jobs/${EDGE_RUN_DELIVERED.job_id}/runs/${EDGE_RUN_DELIVERED.id}`,
      status: 200,
    },
    {
      name: 'L5 run expiré sur un site edge',
      method: 'GET',
      path: `/jobs/${EDGE_RUN_EXPIRED.job_id}/runs/${EDGE_RUN_EXPIRED.id}`,
      status: 200,
    },
    { name: 'L5 enrôlement', method: 'GET', path: '/enrollments/enr_poste_source_cholet', status: 200 },
    {
      name: 'L5 révoquer un enrôlement',
      method: 'DELETE',
      path: '/enrollments/enr_poste_source_cholet',
      status: 202,
    },
    // --- bridges ----------------------------------------------------------------------------
    { name: 'L5 bridges', method: 'GET', path: '/bridges', query: 'page=0&size=20', status: 200 },
    {
      name: 'L5 créer un bridge',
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
      name: 'L5 créer un bridge yarn sans métadonnées',
      method: 'POST',
      path: '/bridges',
      body: { type: 'yarn', metadata: { project_id: 'prj_conso' } },
      contentType: vnd('bridge'),
      status: 400,
    },
    {
      name: 'L5 modifier un bridge',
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
    { name: 'L5 supprimer un bridge', method: 'DELETE', path: '/bridges/brg_yarn_cdh_nantes', status: 202 },
    // --- streams ----------------------------------------------------------------------------
    { name: 'L5 streams', method: 'GET', path: '/streams', status: 200 },
    {
      name: 'L5 créer un stream Kafka géré',
      method: 'POST',
      path: '/streams',
      body: toStreamPayload({
        ...streamDefaults(streamCatalogs),
        name: 'releves-compteurs',
        conf: 'log.retention.hours=24',
      }),
      contentType: vnd('stream'),
      status: 201,
    },
    {
      name: 'L5 créer un stream Pulsar géré',
      method: 'POST',
      path: '/streams',
      body: toStreamPayload({ ...streamDefaults(streamCatalogs), name: 'evenements', engine: 'pulsar' }),
      contentType: vnd('stream'),
      status: 201,
    },
    {
      name: 'L5 créer un stream externe',
      method: 'POST',
      path: '/streams',
      body: toStreamPayload({
        ...streamDefaults(streamCatalogs),
        name: 'amont',
        engine: 'external',
        username: 'lecteur',
      }),
      contentType: vnd('stream'),
      status: 201,
    },
    {
      // Mesuré sur dev le 2026-10-19 : sans identité, 400 MISSING_PARAMETER sur `identity_id`.
      name: 'L5 stream sans identité',
      method: 'POST',
      path: '/streams',
      body: toStreamPayload({ ...streamDefaults(streamCatalogs), name: 'sans-identite', identity: '' }),
      contentType: vnd('stream'),
      status: 400,
    },
    {
      name: 'L5 stream externe sans identité',
      method: 'POST',
      path: '/streams',
      body: toStreamPayload({
        ...streamDefaults(streamCatalogs),
        name: 'amont-sans',
        engine: 'external',
        identity: '',
      }),
      contentType: vnd('stream'),
      status: 400,
    },
    {
      name: 'L5 stream : clé de configuration réservée',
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
    { name: 'L5 stream', method: 'GET', path: '/streams/str_mesures_postes', status: 200 },
    // --- explorateur de flux (lecture seule) ------------------------------------------------
    {
      name: 'L5 explorer un flux : les sujets',
      method: 'POST',
      path: '/streams/str_mesures_postes/inspect',
      body: {},
      contentType: 'application/json',
      status: 200,
    },
    {
      name: 'L5 explorer un sujet : partitions et messages',
      method: 'POST',
      path: '/streams/str_mesures_postes/inspect',
      body: { topic: 'mesures.postes', limit: 20 },
      contentType: 'application/json',
      status: 200,
    },
    {
      name: 'L5 explorer un flux, limite hors bornes',
      method: 'POST',
      path: '/streams/str_mesures_postes/inspect',
      body: { limit: 500 },
      contentType: 'application/json',
      status: 400,
    },
    {
      name: 'L5 explorer un flux externe',
      method: 'POST',
      path: '/streams/str_alertes_reseau/inspect',
      body: {},
      contentType: 'application/json',
      status: 501,
    },
    {
      name: 'L5 explorer un flux inconnu',
      method: 'POST',
      path: '/streams/str_inconnu/inspect',
      body: {},
      contentType: 'application/json',
      status: 404,
    },
    {
      name: 'L5 modifier un stream',
      method: 'PATCH',
      path: '/streams/str_mesures_postes',
      body: toJsonPatch(
        stream,
        toStreamEditPayload(stream, { ...streamValuesOf(stream), description: 'Mesures à la minute.' }),
      ),
      contentType: PATCH,
      status: 200,
    },
    { name: 'L5 supprimer un stream', method: 'DELETE', path: '/streams/str_alertes_reseau', status: 202 },
    // --- espaces de travail ------------------------------------------------------------------
    {
      name: 'L5 espaces de travail',
      method: 'GET',
      path: '/workspaces',
      query: 'page=0&size=100',
      status: 200,
    },
    {
      name: 'L5 créer un Jupyter',
      method: 'POST',
      path: '/workspaces',
      body: toWorkspacePayload({ ...workspaceDefaults('jupyter', CATALOGS), name: 'jupyter-essai' }),
      contentType: vnd('workspace'),
      status: 201,
    },
    {
      name: 'L5 SAS Studio pas encore livré',
      method: 'POST',
      path: '/workspaces',
      body: toWorkspacePayload({ ...workspaceDefaults('sas-studio', CATALOGS), name: 'sas-essai' }),
      contentType: vnd('workspace'),
      status: 501,
    },
    { name: 'L5 espace de travail', method: 'GET', path: '/workspaces/wks-jupyter-conso', status: 200 },
    {
      name: 'L5 renommer un espace',
      method: 'PATCH',
      path: '/workspaces/wks-jupyter-conso',
      body: [{ op: 'replace', path: '/description', value: 'Exploration.' }],
      contentType: PATCH,
      status: 200,
    },
    {
      name: 'L5 définition d’un espace',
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
    { name: 'L5 supprimer un espace', method: 'DELETE', path: '/workspaces/wks-jupyter-meteo', status: 202 },
    {
      name: 'L5 déposer dans un espace',
      method: 'POST',
      path: '/workspaces/wks-jupyter-conso/files',
      query: 'path=/carnets',
      parts: [{ name: 'filename', filename: 'analyse.ipynb', type: 'application/json', content: '{}' }],
      status: 201,
    },
    {
      name: 'L5 journal d’un espace',
      method: 'GET',
      path: '/workspaces/wks-jupyter-conso/logs',
      status: 200,
    },
    // --- endpoints de serving ---------------------------------------------------------------
    {
      name: 'L5 endpoints',
      method: 'GET',
      path: `${PROJECT}/endpoints`,
      query: 'page=0&size=20',
      status: 200,
    },
    {
      name: 'L5 créer un endpoint',
      method: 'POST',
      path: `${PROJECT}/endpoints`,
      body: toEndpointPayload({
        ...endpointDefaults(CATALOGS),
        name: 'prevision-pointe',
        model: 'mdl_conso_temperature@mv_conso_2',
        infrastructure: 'inf_graal_run',
      }),
      contentType: vnd('endpoint'),
      status: 201,
    },
    { name: 'L5 endpoint', method: 'GET', path: `${PROJECT}/endpoints/ept_prevision_conso`, status: 200 },
    {
      name: 'L5 définition d’un endpoint',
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
      name: 'L5 supprimer un endpoint',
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

/** Écarts DU CONTRAT rencontrés par le lot L5 (mêmes règles que `CONTRACT_DEFECTS`). */
export const L5_CONTRACT_DEFECTS: Record<string, { proof: string; symptom: string }> = {
  'L5 créer un bridge yarn sans métadonnées': {
    proof:
      'BridgeManager#checkYarnBridge lève INVALID_DEFINITION (corps Error, média type error) — merged.yaml ' +
      'déclare le 400 de createBridge sans contenu',
    symptom: 'non déclaré (aucun corps)',
  },
  'L5 usages du tenant': {
    proof:
      'Usage.java : `private Map<String, String> dimensions` — merged.yaml déclare `dimensions: {type: string, ' +
      'additionalProperties: {type: string}}` (un objet, typé chaîne par le générateur)',
    symptom: '$[0].dimensions : chaîne attendue, object reçu',
  },
  'L5 usages d’un projet': {
    proof:
      'Usage.java : `private Map<String, String> dimensions` — merged.yaml déclare `dimensions: {type: string, ' +
      'additionalProperties: {type: string}}` (un objet, typé chaîne par le générateur)',
    symptom: '$[0].dimensions : chaîne attendue, object reçu',
  },
};
