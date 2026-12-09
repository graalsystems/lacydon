// SPDX-License-Identifier: Apache-2.0
import { getResponse, type RequestHandler } from 'msw';
import { beforeEach, describe, expect, it } from 'vitest';
import { JOBS, RUN } from '@/features/design-lab/fixtures';
import acte3 from '@/features/editor/fixtures/acte3.dag.json';
import { toCreatePayload, toEditPayload } from '@/features/data/catalog/catalog-forms';
import * as mlForms from '@/features/ml/ml-forms';
import { stageTransition } from '@/features/ml/models/model-stage';
import { jobDefaults, LOWCODE_DAG_KEY, toJobPayload } from '@/features/jobs/job-types';
import { addTask, taskKey, toWorkflowPayload } from '@/features/workflows/workflow-tasks';
import { toJsonPatch } from '@graal/api';
import { findOperation, missingRequiredQuery, requestSchema, responseSchema, validate } from '@/test/openapi';
import * as accessForms from '@/features/access/access-forms';
import { resetAccessDb } from './access-db';
import { resetAdminDb } from './admin-db';
import { resetAuditDb } from './audit-db';
import { resetBillingDb } from './billing-db';
import { billingCases, BILLING_CONTRACT_DEFECTS } from './handlers.contract.billing';
import { resetStyleDb, seedLogo, seedStyle } from './style-handlers';
import { resetSecretStoreDb } from './secret-store-handlers';
import { secretStoreCases } from './handlers.contract.secret-store';
import { resetKerberosDb } from './kerberos-handlers';
import { kerberosCases } from './handlers.contract.kerberos';
import { kerberosK2Cases } from './handlers.contract.kerberos-k2';
import { resetKerberosK2Db } from './kerberos-k2-handlers';
import { resetScimDb } from './scim-handlers';
import { scimCases } from './handlers.contract.scim';
import { resetMfaDb } from './mfa-handlers';
import { l5Cases, L5_CONTRACT_DEFECTS } from './handlers.contract.l5';
import { l07Cases, L07_CONTRACT_DEFECTS } from './handlers.contract.l07';
import { catalogueCases } from './handlers.contract.catalogue';
import { resetCatalogueDb } from './catalogue-db';
import { socialCases, SOCIAL_CONTRACT_DEFECTS } from './handlers.contract.social';
import { orchestrationCases } from './handlers.contract.orchestration';
import { workflowsCases, WORKFLOWS_CONTRACT_DEFECTS } from './handlers.contract.workflows';
import { liaisonsCases, LIAISONS_CONTRACT_DEFECTS } from './handlers.contract.liaisons';
import { alertsCases } from './handlers.contract.alerts';
import { ecartsCases, ECARTS_CONTRACT_DEFECTS } from './handlers.contract.ecarts';
import {
  managedWarehouseCases,
  MANAGED_WAREHOUSE_CONTRACT_DEFECTS,
} from './handlers.contract.entrepots-geres';
import { datastoreCases, DATASTORE_CONTRACT_DEFECTS } from './handlers.contract.magasins';
import { resetDatastoreDb } from './datastore-handlers';
import { resetAlertsMock } from './alerts-handlers';
import { resetOrchestrationMock } from './orchestration-handlers';
import { aiCases } from './handlers.contract.ai';
import { resetAiDb } from './ai-db';
import { resetL07Db } from './l07-db';
import { resetSocialDb } from './social-db';
import { resetDataDb } from './data-db';
import { resetDb } from './db';
import { MOCK_EXPERIMENT_ID, MOCK_MODEL_ID, mlDb, resetMlDb } from './ml-db';
import { resetWorkloadsDb } from './workloads-db';
import { AGENT_ASSIGNMENT_ID, handlers, MOCK_PROJECT_ID } from './handlers';

/**
 * Les mocks MSW ne doivent rien inventer : chaque réponse qu'ils rendent est validée contre le
 * contrat du **backend** (`backend/protocol/src/main/resources/merged.yaml`), média type compris.
 *
 * Trois gardes :
 *   1. chaque handler correspond à une opération qui existe au contrat ;
 *   2. chaque handler est exercé par au moins un cas ci-dessous (un handler ajouté sans cas fait
 *      échouer le test — on ne peut pas grossir les mocks sans les valider) ;
 *   3. chaque cas : statut attendu, média type déclaré pour ce statut, corps conforme au schéma,
 *      et corps de REQUÊTE conforme lui aussi (ce que la console envoie).
 */
const API = '/api/v1';
const ORIGIN = 'http://localhost:3000';
const JOB = JOBS[0]!.id;
const OTHER_JOB = JOBS[1]!.id;
const WORKFLOW = 'wf_conso_daily';
const WORKFLOW_RUN = 'wfr_conso_42';
const BUCKET = 'bkt_energie_demo';
const WAREHOUSE = 'dwh_trino_conso';
const EXPERIMENTS = `/projects/prj_conso/experiments`;
const EXPERIMENT = `${EXPERIMENTS}/${MOCK_EXPERIMENT_ID}`;
const MODEL = `/models/${MOCK_MODEL_ID}`;
const vnd = (resource: string) => `application/vnd.graal.systems.v1.${resource}+json`;
/** Une couleur de LOCATAIRE (donnée de `Style.metadata`), pas une couleur d'interface : `#` + 6 chiffres. */
const tenantColor = (digits: string) => `#${digits}`;

type Case = {
  name: string;
  method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';
  path: string;
  query?: string;
  body?: unknown;
  /** Corps brut (un PNG, un SVG) : envoyé tel quel, sans `JSON.stringify`. */
  raw?: string;
  contentType?: string;
  /** `Accept` de la requête ; par défaut celui du client (`application/*+json`). */
  accept?: string;
  /** En-têtes en plus (`X-Cursor` d'une timeline). */
  headers?: Record<string, string>;
  /**
   * Corps multipart (`uploadFile`), une pièce par entrée. Encodé à la main : sous jsdom, le
   * `FormData` global (jsdom) et le `Request` de Node (undici) ne se comprennent pas.
   */
  parts?: { name: string; filename: string; type: string; content: string }[];
  tenant?: string;
  /** État du mock à poser avant la requête (après la remise à zéro). */
  setup?: () => void;
  status: number;
};

const CASES: Case[] = [
  { name: 'lookup tenant', method: 'GET', path: '/tenants/energie-demo', status: 200 },
  { name: 'lookup tenant inconnu', method: 'GET', path: '/tenants/inconnu', status: 404 },
  { name: 'tenants', method: 'GET', path: '/tenants', status: 200 },
  { name: 'moi', method: 'GET', path: '/me', status: 200 },
  {
    name: 'permissions',
    method: 'GET',
    path: '/permissions',
    query: `resource_type=project&resource_id=${MOCK_PROJECT_ID}&principal_type=user&principal_id=usr_camille`,
    status: 200,
  },
  { name: "types d'instance", method: 'GET', path: '/instance-types', status: 200 },
  { name: 'infrastructures (une, globale)', method: 'GET', path: '/infrastructures', status: 200 },
  {
    name: 'infrastructures (plusieurs)',
    method: 'GET',
    path: '/infrastructures',
    tenant: 'graal-admin',
    status: 200,
  },
  { name: 'graphes', method: 'GET', path: '/graphs', status: 200 },
  {
    name: 'créer un graphe',
    method: 'POST',
    path: '/graphs',
    body: { name: 'essai', type: 'lowcode', metadata: { flow: { nodes: [], edges: [] } } },
    contentType: vnd('graph'),
    status: 201,
  },
  { name: 'graphe', method: 'GET', path: '/graphs/gph_conso', status: 200 },
  {
    name: 'modifier un graphe',
    method: 'PATCH',
    path: '/graphs/gph_conso',
    body: [{ op: 'replace', path: '/name', value: 'conso-regionale-v2' }],
    contentType: 'application/json-patch+json',
    status: 200,
  },
  { name: 'supprimer un graphe', method: 'DELETE', path: '/graphs/gph_meteo', status: 204 },
  { name: 'rôles', method: 'GET', path: '/roles', status: 200 },
  { name: 'rôle', method: 'GET', path: '/roles/rol_project_owner', status: 200 },
  { name: 'permissions du rôle', method: 'GET', path: '/roles/rol_project_owner/permissions', status: 200 },
  {
    name: 'créer un rôle',
    method: 'POST',
    path: '/roles',
    body: { name: 'Data Steward', description: 'Catalogue.' },
    contentType: vnd('role'),
    status: 201,
  },
  { name: 'supprimer un rôle', method: 'DELETE', path: '/roles/rol_job_reader', status: 202 },
  { name: 'affectations', method: 'GET', path: '/assignments', status: 200 },
  { name: 'affectation', method: 'GET', path: `/assignments/${AGENT_ASSIGNMENT_ID}`, status: 200 },
  {
    name: 'créer une affectation',
    method: 'POST',
    path: '/assignments',
    body: {
      resource_type: 'project',
      resource_id: MOCK_PROJECT_ID,
      principal_type: 'user',
      principal_id: 'usr_yanis',
      role_id: 'rol_project_reader',
    },
    contentType: vnd('assignment'),
    status: 201,
  },
  { name: 'révoquer', method: 'DELETE', path: `/assignments/${AGENT_ASSIGNMENT_ID}`, status: 202 },
  { name: 'audit', method: 'GET', path: '/auditlogs', status: 200 },
  { name: 'identités', method: 'GET', path: '/identities', status: 200 },
  { name: 'utilisateurs', method: 'GET', path: '/users', status: 200 },
  { name: 'notifications', method: 'GET', path: '/notifications', status: 200 },
  {
    name: 'envoyer une notification',
    method: 'POST',
    path: '/notifications',
    body: { icon: 'agent', to: 'usr_camille', subject: 'run', body: 'lancé', vars: { actor: 'agent-mcp' } },
    contentType: vnd('notification'),
    status: 201,
  },
  { name: 'stats workflow', method: 'GET', path: `/workflows/${WORKFLOW}/stats`, status: 200 },
  {
    name: 'import Oozie, essai à blanc (ADR 0105, H5)',
    method: 'POST',
    path: '/projects/prj_conso/imports/oozie',
    body: { workflow_xml: '<workflow-app name="w"><start to="a"/></workflow-app>', dry_run: true },
    contentType: 'application/json',
    accept: vnd('oozieimport'),
    status: 200,
  },
  {
    name: 'import Oozie, appliqué',
    method: 'POST',
    path: '/projects/prj_conso/imports/oozie',
    body: {
      workflow_xml: '<workflow-app name="w"><start to="a"/></workflow-app>',
      instance_type: 'Standard_General_G4_v1',
      identity_id: 'idt_agent_mcp',
      dry_run: false,
    },
    contentType: 'application/json',
    accept: vnd('oozieimport'),
    status: 201,
  },
  {
    name: 'import Oozie, XML refusé',
    method: 'POST',
    path: '/projects/prj_conso/imports/oozie',
    body: { workflow_xml: 'pas du xml', dry_run: true },
    contentType: 'application/json',
    status: 400,
  },
  {
    name: 'événements run de workflow',
    method: 'GET',
    path: `/workflows/${WORKFLOW}/runs/${WORKFLOW_RUN}/events`,
    status: 200,
  },
  {
    name: 'run de workflow',
    method: 'GET',
    path: `/workflows/${WORKFLOW}/runs/${WORKFLOW_RUN}`,
    status: 200,
  },
  {
    name: 'arrêter un run de workflow',
    method: 'PATCH',
    path: `/workflows/${WORKFLOW}/runs/wfr_conso_43`,
    body: [{ op: 'replace', path: '/status', value: 'killed' }],
    contentType: 'application/json-patch+json',
    status: 200,
  },
  {
    name: 'supprimer un run de workflow',
    method: 'DELETE',
    path: `/workflows/${WORKFLOW}/runs/${WORKFLOW_RUN}`,
    status: 204,
  },
  { name: 'runs de workflow', method: 'GET', path: `/workflows/${WORKFLOW}/runs`, status: 200 },
  {
    name: 'lancer un workflow',
    method: 'POST',
    path: `/workflows/${WORKFLOW}/runs`,
    body: { infrastructure_id: 'inf_graal_run' },
    contentType: vnd('workflowrun'),
    status: 201,
  },
  { name: 'workflow', method: 'GET', path: `/workflows/${WORKFLOW}`, status: 200 },
  {
    name: 'modifier un workflow',
    method: 'PATCH',
    path: `/workflows/${WORKFLOW}`,
    body: [{ op: 'replace', path: '/description', value: 'Quotidien.' }],
    contentType: 'application/json-patch+json',
    status: 200,
  },
  { name: 'supprimer un workflow', method: 'DELETE', path: '/workflows/wf_conso_hebdo', status: 204 },
  { name: 'coûts d’un job', method: 'GET', path: '/costs', query: `for=job&job=${JOB}`, status: 200 },
  {
    name: 'créer un projet',
    method: 'POST',
    path: '/projects',
    body: { name: 'nouveau-projet', badge: 'primary' },
    contentType: vnd('project'),
    status: 201,
  },
  { name: 'workflows du projet', method: 'GET', path: `/projects/${MOCK_PROJECT_ID}/workflows`, status: 200 },
  {
    name: 'créer un workflow',
    method: 'POST',
    path: `/projects/${MOCK_PROJECT_ID}/workflows`,
    body: { name: 'essai', schedule: { type: 'once' } },
    contentType: vnd('workflow'),
    status: 201,
  },
  {
    // Corps du VRAI `toWorkflowPayload` : un job, puis un script qui en dépend (acte 4).
    name: 'créer un workflow à deux étapes',
    method: 'POST',
    path: `/projects/${MOCK_PROJECT_ID}/workflows`,
    body: toWorkflowPayload(
      (() => {
        const values = {
          name: 'conso-verifie',
          scheduleType: 'cron',
          cronExpression: '0 6 * * *',
          ...addTask({}),
        };
        const withSecond = { ...values, ...addTask(values) };
        return {
          ...withSecond,
          [taskKey(1, 'Name')]: 'ingestion',
          [taskKey(1, 'Ref')]: JOB,
          [taskKey(2, 'Name')]: 'verification',
          [taskKey(2, 'Kind')]: 'script',
          [taskKey(2, 'Script')]: ['test -n "$(ls /workspace)"'],
        };
      })(),
    ),
    contentType: vnd('workflow'),
    status: 201,
  },
  { name: 'stats du job', method: 'GET', path: `/jobs/${JOB}/stats`, status: 200 },
  {
    name: 'modifier un job',
    method: 'PATCH',
    path: `/jobs/${JOB}`,
    body: [{ op: 'replace', path: '/timeout_seconds', value: 1800 }],
    contentType: 'application/json-patch+json',
    status: 200,
  },
  { name: 'job', method: 'GET', path: `/jobs/${JOB}`, status: 200 },
  { name: 'projets', method: 'GET', path: '/projects', status: 200 },
  {
    name: 'projets d’un tenant neuf',
    method: 'GET',
    path: '/projects',
    tenant: 'collectivite-nord',
    status: 200,
  },
  { name: 'projet', method: 'GET', path: `/projects/${MOCK_PROJECT_ID}`, status: 200 },
  { name: 'projet inconnu', method: 'GET', path: '/projects/prj_inconnu', status: 404 },
  { name: 'jobs du projet', method: 'GET', path: `/projects/${MOCK_PROJECT_ID}/jobs`, status: 200 },
  // 2026-11-06 — « Utilisé par » des secrets : tous les jobs du locataire, `secrets` compris.
  { name: 'jobs du locataire', method: 'GET', path: '/jobs', query: 'page=0&size=200', status: 200 },
  {
    name: 'jobs du locataire (vide)',
    method: 'GET',
    path: '/jobs',
    tenant: 'collectivite-nord',
    status: 200,
  },
  // Corps produits par le VRAI `toJobPayload` de l'assistant : ce que la console enverra.
  {
    name: 'créer un job python (type prouvé)',
    method: 'POST',
    path: `/projects/${MOCK_PROJECT_ID}/jobs`,
    body: toJobPayload(MOCK_PROJECT_ID, {
      ...jobDefaults('python'),
      name: 'essai-python',
      module: 'main',
      scheduleType: 'cron',
      cronExpression: '0 6 * * *',
      infrastructureId: 'inf_graal_run',
      libraries: ['libs/outils.whl'],
    }),
    contentType: vnd('job'),
    status: 201,
  },
  // Prouvé sur le banc le 2026-11-05 (ADR 0105, dev/smoke/types-plateforme-banc.sh) : le mock le crée.
  {
    name: 'créer un job kafka-mirror (prouvé : 201)',
    method: 'POST',
    path: `/projects/${MOCK_PROJECT_ID}/jobs`,
    body: toJobPayload(MOCK_PROJECT_ID, { ...jobDefaults('kafka-mirror'), name: 'essai-kafka-mirror' }),
    contentType: vnd('job'),
    status: 201,
  },
  // ADR 0110 : un pipeline dlt tiré de git, prouvé sur dev le 2026-11-09 (run ef417a78).
  {
    name: 'créer un job dlt (201)',
    method: 'POST',
    path: `/projects/${MOCK_PROJECT_ID}/jobs`,
    body: toJobPayload(MOCK_PROJECT_ID, {
      ...jobDefaults('dlt'),
      name: 'essai-dlt',
      repositoryUrl: 'https://git.exemple.fr/data/pipelines.git',
      dltModule: 'pipelines.entra',
    }),
    contentType: vnd('job'),
    status: 201,
  },
  // Prouvé depuis le 2026-11-04 (registre §0) : le DAG du graphe part dans `options.definition`.
  {
    name: 'créer un job low-code (201)',
    method: 'POST',
    path: `/projects/${MOCK_PROJECT_ID}/jobs`,
    body: toJobPayload(MOCK_PROJECT_ID, {
      ...jobDefaults('lowcode'),
      name: 'essai-lowcode',
      definition: 'gph_conso',
      [LOWCODE_DAG_KEY]: acte3,
    }),
    contentType: vnd('job'),
    status: 201,
  },
  // Sqoop clé en main (ADR 0071) : `connection_id` au contrat ; la définition passe, puis le 501 du type.
  {
    name: 'créer un job sqoop sur une connexion du projet (201)',
    method: 'POST',
    path: `/projects/${MOCK_PROJECT_ID}/jobs`,
    body: toJobPayload(MOCK_PROJECT_ID, {
      ...jobDefaults('apachesqoop'),
      name: 'import-conso',
      connectionId: 'cnx_pg_conso',
      command: 'import --table conso --hive-import --hive-table demo.conso',
    }),
    contentType: vnd('job'),
    status: 201,
  },
  {
    name: 'créer un job sqoop sur une connexion avec --connect (400)',
    method: 'POST',
    path: `/projects/${MOCK_PROJECT_ID}/jobs`,
    body: toJobPayload(MOCK_PROJECT_ID, {
      ...jobDefaults('apachesqoop'),
      name: 'import-conso',
      connectionId: 'cnx_pg_conso',
      command: 'import --connect jdbc:postgresql://pg/conso --table conso',
      passwordEnv: 'PG_PASSWORD',
    }),
    contentType: vnd('job'),
    status: 400,
  },
  { name: 'stats du projet', method: 'GET', path: `/projects/${MOCK_PROJECT_ID}/stats`, status: 200 },
  {
    name: 'derniers runs du projet',
    method: 'GET',
    path: `/projects/${MOCK_PROJECT_ID}/runs`,
    query: 'number=50',
    status: 200,
  },
  { name: 'runs du job', method: 'GET', path: `/jobs/${JOB}/runs`, status: 200 },
  {
    name: 'lancer un job',
    method: 'POST',
    path: `/jobs/${OTHER_JOB}/runs`,
    body: { infrastructure_id: 'inf_graal_run' },
    contentType: vnd('jobrun'),
    status: 201,
  },
  { name: 'journal du run', method: 'GET', path: `/jobs/${JOB}/runs/${RUN.id}/logs`, status: 200 },
  {
    name: 'journal du run en direct (SSE)',
    method: 'GET',
    path: `/jobs/${JOB}/runs/${RUN.id}/logs/stream`,
    accept: 'text/event-stream',
    status: 200,
  },
  {
    name: 'journal complet du run (texte)',
    method: 'GET',
    path: `/jobs/${JOB}/runs/${RUN.id}/logs/download`,
    accept: 'text/plain',
    status: 200,
  },
  { name: 'run', method: 'GET', path: `/jobs/${JOB}/runs/${RUN.id}`, status: 200 },
  { name: 'événements du run', method: 'GET', path: `/jobs/${JOB}/runs/${RUN.id}/events`, status: 200 },
  { name: 'mesures du run', method: 'GET', path: `/jobs/${JOB}/runs/${RUN.id}/measures`, status: 200 },
  {
    name: 'mesures d’un run inconnu',
    method: 'GET',
    path: `/jobs/${JOB}/runs/run_inconnu/measures`,
    status: 404,
  },
  { name: 'noms de mesure du job', method: 'GET', path: `/jobs/${JOB}/measures`, status: 200 },
  {
    name: 'série d’une mesure du job',
    method: 'GET',
    path: `/jobs/${JOB}/measures/dbt.rows_affected`,
    query: 'from=2026-09-01T00:00:00Z',
    status: 200,
  },
  { name: 'rapport du run', method: 'GET', path: `/jobs/${JOB}/runs/${RUN.id}/report`, status: 200 },
  {
    name: 'rapport d’un run inconnu',
    method: 'GET',
    path: `/jobs/${OTHER_JOB}/runs/run_inconnu/report`,
    status: 404,
  },
  {
    name: 'métrique du run',
    method: 'GET',
    path: `/jobs/${JOB}/runs/${RUN.id}/metrics`,
    query: 'metric=cpu&from=2026-09-24T09:00:00Z&to=2026-09-24T10:00:00Z',
    status: 200,
  },
  { name: 'fichiers du run', method: 'GET', path: `/jobs/${JOB}/runs/${RUN.id}/files`, status: 200 },
  {
    name: 'fichier du run',
    method: 'GET',
    path: `/jobs/${JOB}/runs/${RUN.id}/files/${encodeURIComponent('curated/conso_temperature/year=2024/part-00000-8f2c.snappy.parquet')}`,
    status: 200,
  },
  {
    name: 'annuler un run',
    method: 'PATCH',
    path: `/jobs/${JOB}/runs/${RUN.id}`,
    body: [{ op: 'replace', path: '/status', value: 'killed' }],
    contentType: 'application/json-patch+json',
    status: 200,
  },

  // --- lot L2 : Données ----------------------------------------------------
  // Buckets et explorateur (`findBuckets`, `getDataFiles`, `downloadFile`, `uploadFile`, `deleteFiles`).
  { name: 'buckets', method: 'GET', path: '/buckets', status: 200 },
  {
    name: 'buckets d’un tenant neuf',
    method: 'GET',
    path: '/buckets',
    tenant: 'collectivite-nord',
    status: 200,
  },
  { name: 'bucket', method: 'GET', path: `/buckets/${BUCKET}`, status: 200 },
  { name: 'bucket managé', method: 'GET', path: '/buckets/bkt_modeles', status: 200 },
  { name: 'bucket inconnu', method: 'GET', path: '/buckets/bkt_inconnu', status: 404 },
  {
    name: 'dossiers du bucket',
    method: 'GET',
    path: `/buckets/${BUCKET}/data`,
    query: 'path=raw%2F',
    status: 200,
  },
  {
    name: 'fichiers du bucket',
    method: 'GET',
    path: `/buckets/${BUCKET}/data`,
    query: `path=${encodeURIComponent('curated/conso_temperature/year=2024/')}`,
    status: 200,
  },
  {
    // `Accept: application/octet-stream` : sinon le routeur backend LISTE au lieu de télécharger.
    name: 'télécharger un fichier',
    method: 'GET',
    path: `/buckets/${BUCKET}/data`,
    query: `download&path=${encodeURIComponent('raw/eco2mix-brut/eco2mix-regional-cons-def-2025.csv')}`,
    accept: 'application/octet-stream',
    status: 200,
  },
  {
    // `Range` (2026-10-30) : 206 + `Content-Range`, les 512 premiers Kio d'un aperçu texte.
    name: 'une plage d’un fichier',
    method: 'GET',
    path: `/buckets/${BUCKET}/data`,
    query: `download&path=${encodeURIComponent('raw/eco2mix-brut/eco2mix-regional-cons-def-2025.csv')}`,
    accept: 'application/octet-stream',
    headers: { Range: 'bytes=0-524287' },
    status: 206,
  },
  {
    // Une plage hors de l'objet : 416, `Content-Range: bytes */taille`, sans corps.
    name: 'une plage hors du fichier',
    method: 'GET',
    path: `/buckets/${BUCKET}/data`,
    query: `download&path=${encodeURIComponent('raw/eco2mix-brut/eco2mix-regional-cons-def-2025.csv')}`,
    accept: 'application/octet-stream',
    headers: { Range: 'bytes=999999999-' },
    status: 416,
  },
  {
    name: 'déposer un fichier',
    method: 'POST',
    path: `/buckets/${BUCKET}/data`,
    query: 'path=raw%2F',
    accept: '*/*',
    parts: [{ name: 'filename', filename: 'essai.csv', type: 'text/csv', content: 'a;b\n1;2\n' }],
    status: 201,
  },
  {
    name: 'supprimer un fichier',
    method: 'DELETE',
    path: `/buckets/${BUCKET}/data`,
    query: 'path=LISEZMOI.md',
    status: 202,
  },
  // Catalogue : couches > bases > tables > champs, corps produits par les VRAIS `toCreatePayload`.
  { name: 'couches', method: 'GET', path: '/layers', status: 200 },
  {
    name: 'couches d’un tenant neuf',
    method: 'GET',
    path: '/layers',
    tenant: 'collectivite-nord',
    status: 200,
  },
  {
    name: 'créer une couche',
    method: 'POST',
    path: '/layers',
    body: toCreatePayload('layer', { technicalName: 'gold', name: 'Gold', description: 'Agrégats publiés.' }),
    contentType: vnd('layer'),
    status: 201,
  },
  { name: 'couche', method: 'GET', path: '/layers/raw', status: 200 },
  { name: 'couche inconnue', method: 'GET', path: '/layers/inconnue', status: 404 },
  {
    name: 'modifier une couche',
    method: 'PATCH',
    path: '/layers/curated',
    body: [{ op: 'replace', path: '/description', value: 'Données préparées.' }],
    contentType: 'application/json-patch+json',
    status: 200,
  },
  { name: 'supprimer une couche', method: 'DELETE', path: '/layers/curated', status: 202 },
  { name: 'bases', method: 'GET', path: '/layers/raw/databases', status: 200 },
  {
    name: 'créer une base',
    method: 'POST',
    path: '/layers/raw/databases',
    body: toCreatePayload('database', { technicalName: 'meteo', name: '', description: '' }),
    contentType: vnd('database'),
    status: 201,
  },
  { name: 'base', method: 'GET', path: '/layers/raw/databases/energie_demo', status: 200 },
  {
    name: 'modifier une base',
    method: 'PATCH',
    path: '/layers/raw/databases/energie_demo',
    body: [{ op: 'replace', path: '/name', value: 'Énergie (démo)' }],
    contentType: 'application/json-patch+json',
    status: 200,
  },
  {
    name: 'supprimer une base',
    method: 'DELETE',
    path: '/layers/curated/databases/energie_demo',
    status: 202,
  },
  { name: 'tables', method: 'GET', path: '/layers/raw/databases/energie_demo/tables', status: 200 },
  {
    name: 'créer une table',
    method: 'POST',
    path: '/layers/curated/databases/energie_demo/tables',
    body: toCreatePayload('table', {
      technicalName: 'conso_mensuelle',
      name: '',
      description: 'Vue mensuelle.',
      uri: 's3://energie-demo/curated/conso_mensuelle/',
      tableType: 'file',
      format: 'iceberg',
    }),
    contentType: vnd('table'),
    status: 201,
  },
  { name: 'table', method: 'GET', path: '/layers/raw/databases/energie_demo/tables/eco2mix', status: 200 },
  {
    // JSON Patch produit par le VRAI formulaire de définition (objet complet → `toJsonPatch`).
    name: 'modifier une table',
    method: 'PATCH',
    path: '/layers/raw/databases/energie_demo/tables/eco2mix',
    body: toJsonPatch(
      { technical_name: 'eco2mix', name: 'eco2mix', format: 'parquet' },
      toEditPayload(
        'table',
        { technical_name: 'eco2mix', name: 'eco2mix', format: 'parquet' },
        {
          name: 'éCO2mix',
          description: 'Moyenne quotidienne.',
          uri: '',
          tableType: '',
          format: 'iceberg',
        },
      ),
    ),
    contentType: 'application/json-patch+json',
    status: 200,
  },
  {
    name: 'supprimer une table',
    method: 'DELETE',
    path: '/layers/raw/databases/energie_demo/tables/temperature',
    status: 202,
  },
  {
    name: 'champs',
    method: 'GET',
    path: '/layers/raw/databases/energie_demo/tables/eco2mix/fields',
    status: 200,
  },
  {
    name: 'créer un champ',
    method: 'POST',
    path: '/layers/raw/databases/energie_demo/tables/eco2mix/fields',
    body: toCreatePayload('field', {
      technicalName: 'stockage_batterie',
      name: '',
      description: 'Stockage par batteries, MW.',
      fieldType: 'double',
      nullable: true,
    }),
    contentType: vnd('field'),
    status: 201,
  },
  {
    name: 'champ',
    method: 'GET',
    path: '/layers/raw/databases/energie_demo/tables/eco2mix/fields/consommation',
    status: 200,
  },
  {
    name: 'modifier un champ',
    method: 'PATCH',
    path: '/layers/raw/databases/energie_demo/tables/eco2mix/fields/consommation',
    body: [{ op: 'replace', path: '/nullable', value: false }],
    contentType: 'application/json-patch+json',
    status: 200,
  },
  {
    name: 'supprimer un champ',
    method: 'DELETE',
    path: '/layers/raw/databases/energie_demo/tables/eco2mix/fields/pompage',
    status: 202,
  },
  // Entrepôts SQL (`findDataWarehouses` paginé, détail, tables, migrations, journal).
  { name: 'entrepôts', method: 'GET', path: '/datawarehouses', query: 'page=0&size=20', status: 200 },
  {
    name: 'entrepôts d’un tenant neuf',
    method: 'GET',
    path: '/datawarehouses',
    query: 'page=0&size=20',
    tenant: 'collectivite-nord',
    status: 200,
  },
  { name: 'entrepôt', method: 'GET', path: `/datawarehouses/${WAREHOUSE}`, status: 200 },
  { name: 'entrepôt inconnu', method: 'GET', path: '/datawarehouses/dwh_inconnu', status: 404 },
  { name: 'tables de l’entrepôt', method: 'GET', path: `/datawarehouses/${WAREHOUSE}/tables`, status: 200 },
  {
    name: 'migrations de l’entrepôt',
    method: 'GET',
    path: `/datawarehouses/${WAREHOUSE}/changes`,
    query: 'page=0&size=20',
    status: 200,
  },
  { name: 'journal de l’entrepôt', method: 'GET', path: `/datawarehouses/${WAREHOUSE}/logs`, status: 200 },
  // Aire ML (lot L3) — expériences sous un projet ; corps produits par les VRAIS formulaires.
  { name: 'expériences', method: 'GET', path: EXPERIMENTS, query: 'page=0&size=20', status: 200 },
  {
    name: 'créer une expérience',
    method: 'POST',
    path: EXPERIMENTS,
    body: mlForms.toCreatePayload({ name: ' previsions-conso-horaire ', description: 'Pas horaire.' }),
    contentType: vnd('experiment'),
    status: 201,
  },
  { name: 'expérience', method: 'GET', path: EXPERIMENT, status: 200 },
  { name: 'expérience inconnue', method: 'GET', path: `${EXPERIMENTS}/exp_inconnue`, status: 404 },
  {
    name: 'modifier une expérience',
    method: 'PATCH',
    path: EXPERIMENT,
    body: toJsonPatch(
      { name: 'previsions-conso', description: 'Régression.' },
      mlForms.toEditPayload(
        { name: 'previsions-conso', description: 'Régression.' },
        { name: 'previsions-conso', description: 'Régression, trois modèles.' },
      ),
    ),
    contentType: 'application/json-patch+json',
    status: 200,
  },
  {
    name: 'supprimer une expérience',
    method: 'DELETE',
    path: `${EXPERIMENTS}/exp_detection_anomalies`,
    status: 202,
  },
  { name: 'métriques de l’expérience', method: 'GET', path: `${EXPERIMENT}/metrics`, status: 200 },
  {
    name: 'runs de l’expérience',
    method: 'GET',
    path: `${EXPERIMENT}/runs`,
    query: 'page=0&size=100',
    status: 200,
  },
  { name: 'run d’expérience', method: 'GET', path: `${EXPERIMENT}/runs/run_gbr`, status: 200 },
  { name: 'run d’expérience inconnu', method: 'GET', path: `${EXPERIMENT}/runs/run_inconnu`, status: 404 },
  {
    name: 'supprimer un run d’expérience',
    method: 'DELETE',
    path: `${EXPERIMENT}/runs/run_reglin`,
    status: 202,
  },
  { name: 'métriques du run', method: 'GET', path: `${EXPERIMENT}/runs/run_gbr/metrics`, status: 200 },
  { name: 'paramètres du run', method: 'GET', path: `${EXPERIMENT}/runs/run_gbr/params`, status: 200 },
  // Registre de modèles, au niveau du tenant.
  { name: 'modèles', method: 'GET', path: '/models', query: 'page=0&size=20', status: 200 },
  {
    name: 'modèles d’un tenant neuf',
    method: 'GET',
    path: '/models',
    query: 'page=0&size=20',
    tenant: 'collectivite-nord',
    status: 200,
  },
  {
    name: 'créer un modèle',
    method: 'POST',
    path: '/models',
    body: mlForms.toCreatePayload({ name: 'pointe-hiver', description: '' }),
    contentType: vnd('model'),
    status: 201,
  },
  { name: 'modèle', method: 'GET', path: MODEL, status: 200 },
  { name: 'modèle inconnu', method: 'GET', path: '/models/mdl_inconnu', status: 404 },
  {
    name: 'modifier un modèle',
    method: 'PATCH',
    path: MODEL,
    body: [{ op: 'replace', path: '/description', value: 'Prévisions J+1 et J+2.' }],
    contentType: 'application/json-patch+json',
    status: 200,
  },
  { name: 'supprimer un modèle', method: 'DELETE', path: '/models/mdl_anomalies', status: 202 },
  {
    name: 'versions du modèle',
    method: 'GET',
    path: `${MODEL}/versions`,
    query: 'page=0&size=100',
    status: 200,
  },
  {
    name: 'créer une version',
    method: 'POST',
    path: `${MODEL}/versions`,
    body: mlForms.toVersionPayload(
      mlForms.versionDefaults('3', 'mlflow_artifact:/prj_conso/exp_previsions_conso/run_rf/model/'),
      { runId: 'run_rf', experimentId: MOCK_EXPERIMENT_ID, projectId: 'prj_conso' },
    ),
    contentType: vnd('modelversion'),
    status: 201,
  },
  {
    name: 'métadonnées de la version',
    method: 'GET',
    path: `${MODEL}/versions/mv_conso_2/metadata`,
    status: 200,
  },
  {
    name: 'télécharger une version',
    method: 'GET',
    path: `${MODEL}/versions/mv_conso_2`,
    accept: 'application/octet-stream',
    status: 200,
  },
  {
    // JSON Patch produit par le VRAI changement d'étape (`stageTransition`) sur la graine du mock.
    name: 'changer l’étape d’une version',
    method: 'PATCH',
    path: `${MODEL}/versions/mv_conso_1`,
    body: stageTransition(
      mlDb.versions(mlDb.model(MOCK_MODEL_ID)!, 0, 100).content,
      'mv_conso_1',
      'Staging',
      true,
    )[0]?.operations,
    contentType: 'application/json-patch+json',
    status: 200,
  },
  { name: 'supprimer une version', method: 'DELETE', path: `${MODEL}/versions/mv_conso_1`, status: 202 },

  // --- lot L4 : Accès — corps produits par les VRAIS formulaires (`access-forms.ts`) ----------
  // Utilisateurs.
  { name: 'utilisateur', method: 'GET', path: '/users/usr_yanis', status: 200 },
  { name: 'utilisateur inconnu', method: 'GET', path: '/users/usr_inconnu', status: 404 },
  {
    name: 'créer un utilisateur',
    method: 'POST',
    path: '/users',
    body: accessForms.toMemberCreatePayload({
      username: 'lea.martin',
      firstname: 'Léa',
      lastname: 'Martin',
      email: 'lea.martin@energie-demo.fr',
      password: 'mot-de-passe-initial',
      confirm: 'mot-de-passe-initial',
      description: '',
    }),
    contentType: vnd('user'),
    status: 201,
  },
  {
    name: 'modifier un utilisateur',
    method: 'PATCH',
    path: '/users/usr_yanis',
    body: toJsonPatch(
      { id: 'usr_yanis', firstname: 'Yanis', lastname: 'Benali', email: 'yanis.benali@energie-demo.fr' },
      accessForms.toMemberEditPayload(
        { id: 'usr_yanis', firstname: 'Yanis', lastname: 'Benali', email: 'yanis.benali@energie-demo.fr' },
        {
          firstname: 'Yanis',
          lastname: 'Benali',
          email: 'y.benali@energie-demo.fr',
          description: 'Analyste.',
        },
      ),
    ),
    contentType: 'application/json-patch+json',
    status: 200,
  },
  { name: 'supprimer un utilisateur', method: 'DELETE', path: '/users/usr_claire', status: 202 },
  { name: 'connexions d’un utilisateur', method: 'GET', path: '/users/usr_camille/auditlogs', status: 200 },
  // Groupes.
  { name: 'groupes', method: 'GET', path: '/groups', status: 200 },
  { name: 'groupe', method: 'GET', path: '/groups/grp_data_team', status: 200 },
  { name: 'groupe inconnu', method: 'GET', path: '/groups/grp_inconnu', status: 404 },
  {
    name: 'créer un groupe',
    method: 'POST',
    path: '/groups',
    body: accessForms.toGroupPayload({ name: 'analystes', description: 'Lecture seule.' }),
    contentType: vnd('group'),
    status: 201,
  },
  { name: 'supprimer un groupe', method: 'DELETE', path: '/groups/grp_dsi', status: 202 },
  {
    name: 'supprimer un groupe SCIM (409)',
    method: 'DELETE',
    path: '/groups/grp_entra_analystes',
    status: 409,
  },
  { name: 'groupe SCIM', method: 'GET', path: '/groups/grp_entra_analystes', status: 200 },
  { name: 'utilisateur SCIM', method: 'GET', path: '/users/usr_ines_moreau', status: 200 },
  // Jetons d'agent (identités) : `type: internal` ajouté par `createIdentity`, comme le legacy.
  { name: 'identité', method: 'GET', path: '/identities/idn_agent_mcp', status: 200 },
  { name: 'identité inconnue', method: 'GET', path: '/identities/idn_inconnue', status: 404 },
  {
    name: 'créer un jeton d’agent',
    method: 'POST',
    path: '/identities',
    body: {
      ...accessForms.toTokenPayload({ name: 'agent-previsions', description: 'Agent de l’acte 7.' }),
      type: 'internal',
    },
    contentType: vnd('identity'),
    status: 201,
  },
  {
    name: 'modifier un jeton d’agent',
    method: 'PATCH',
    path: '/identities/idn_agent_mcp',
    body: [{ op: 'replace', path: '/description', value: 'Serveur MCP.' }],
    contentType: 'application/json-patch+json',
    status: 200,
  },
  { name: 'supprimer un jeton d’agent', method: 'DELETE', path: '/identities/idn_agent_mcp', status: 202 },
  {
    // L'affectation qui borne un jeton d'agent (`toTokenGrant`) : `principal_type = client`.
    name: 'borner un jeton d’agent à un projet',
    method: 'POST',
    path: '/assignments',
    body: accessForms.toTokenGrant(
      { kind: 'agent', projectId: MOCK_PROJECT_ID, roleId: 'rol_project_contributor' },
      'idn_agent_mcp',
    ),
    contentType: vnd('assignment'),
    status: 201,
  },
  {
    // L'octroi depuis l'accès d'un secret (`toGrantPayload`).
    name: 'accorder un rôle sur un secret',
    method: 'POST',
    path: '/assignments',
    body: accessForms.toGrantPayload(
      { type: 'secret', id: 'sec_pg_conso' },
      {
        ...accessForms.grantDefaults('group'),
        principalGroup: 'grp_data_team',
        roleId: 'rol_project_reader',
      },
    ),
    contentType: vnd('assignment'),
    status: 201,
  },
  {
    name: 'affectations d’un secret',
    method: 'GET',
    path: '/assignments',
    query: 'resource_type=secret&resource_id=sec_pg_conso',
    status: 200,
  },
  // Jetons API (Applications).
  { name: 'applications', method: 'GET', path: '/applications', status: 200 },
  { name: 'application', method: 'GET', path: '/applications/app_poste_camille', status: 200 },
  { name: 'application inconnue', method: 'GET', path: '/applications/app_inconnue', status: 404 },
  {
    name: 'créer un jeton API',
    method: 'POST',
    path: '/applications',
    body: accessForms.toTokenPayload({ name: 'poste-yanis', description: '' }),
    contentType: vnd('application'),
    status: 201,
  },
  { name: 'supprimer un jeton API', method: 'DELETE', path: '/applications/app_poste_camille', status: 202 },
  // Secrets.
  { name: 'secrets', method: 'GET', path: '/secrets', status: 200 },
  { name: 'secret', method: 'GET', path: '/secrets/sec_pg_conso', status: 200 },
  { name: 'secret inconnu', method: 'GET', path: '/secrets/sec_inconnu', status: 404 },
  {
    name: 'créer un secret',
    method: 'POST',
    path: '/secrets',
    body: accessForms.toSecretCreatePayload({
      name: 'API_METEO_KEY',
      value: 'valeur-factice',
      description: '',
    }),
    contentType: vnd('secret'),
    status: 201,
  },
  {
    name: 'renommer un secret',
    method: 'PATCH',
    path: '/secrets/sec_pg_conso',
    body: toJsonPatch(
      { id: 'sec_pg_conso', name: 'PG_CONSO_PASSWORD' },
      accessForms.toSecretEditPayload(
        { id: 'sec_pg_conso', name: 'PG_CONSO_PASSWORD' },
        { name: 'PG_CONSO_READER_PASSWORD', description: '' },
      ),
    ),
    contentType: 'application/json-patch+json',
    status: 200,
  },
  {
    name: 'remplacer la valeur d’un secret',
    method: 'PATCH',
    path: '/secrets/sec_export_s3',
    body: accessForms.toSecretRotatePatch({ value: 'nouvelle-valeur-factice' }),
    contentType: 'application/json-patch+json',
    status: 200,
  },
  { name: 'supprimer un secret', method: 'DELETE', path: '/secrets/sec_export_s3', status: 202 },
  // Librairies.
  { name: 'librairies', method: 'GET', path: '/libraries', status: 200 },
  {
    name: 'déposer une librairie',
    method: 'POST',
    path: '/libraries',
    parts: [
      { name: 'filename', filename: 'outils-0.4.0-py3-none-any.whl', type: 'application/zip', content: 'PK' },
    ],
    status: 201,
  },
  {
    name: 'télécharger une librairie',
    method: 'GET',
    path: '/libraries/5b0c7d2e-conso-outils',
    accept: '*/*',
    status: 200,
  },
  { name: 'librairie inconnue', method: 'GET', path: '/libraries/inconnue', accept: '*/*', status: 404 },
  {
    // `Range: bytes=-N` (2026-10-30) : 206, les N derniers octets — la première lecture de l'aperçu Parquet.
    name: 'une plage d’une librairie',
    method: 'GET',
    path: '/libraries/5b0c7d2e-conso-outils',
    accept: '*/*',
    headers: { Range: 'bytes=-4' },
    status: 206,
  },
  {
    name: 'supprimer une librairie',
    method: 'DELETE',
    path: '/libraries/9e41a3f8-requirements',
    status: 202,
  },
  // Fournisseurs d'identité.
  { name: 'fournisseurs d’identité', method: 'GET', path: '/identity-providers', status: 200 },
  { name: 'fournisseur d’identité', method: 'GET', path: '/identity-providers/idp_entra', status: 200 },
  { name: 'fournisseur inconnu', method: 'GET', path: '/identity-providers/idp_inconnu', status: 404 },
  {
    name: 'créer un fournisseur d’identité',
    method: 'POST',
    path: '/identity-providers',
    body: accessForms.toIdentityProviderCreatePayload({
      name: 'Google — energie-demo',
      type: 'google',
      clientId: 'client-google',
      clientSecret: 'valeur-factice-google',
      description: '',
    }),
    contentType: vnd('identity-provider'),
    status: 201,
  },
  // F8.8 : OIDC générique, SAML, annuaire LDAP ; configuration dans `metadata`, refus nommés.
  {
    name: 'créer un fournisseur OIDC générique',
    method: 'POST',
    path: '/identity-providers',
    body: accessForms.toIdentityProviderCreatePayload({
      ...accessForms.identityProviderDefaults(),
      name: 'ProConnect',
      type: 'oidc',
      clientId: 'client-proconnect',
      clientSecret: 'valeur-factice-proconnect',
      discoveryUrl: 'https://auth.agentconnect.test/api/v2/.well-known/openid-configuration',
    }),
    contentType: vnd('identity-provider'),
    status: 201,
  },
  {
    name: 'créer un fournisseur SAML',
    method: 'POST',
    path: '/identity-providers',
    body: accessForms.toIdentityProviderCreatePayload({
      ...accessForms.identityProviderDefaults(),
      name: 'IdP SAML',
      type: 'saml',
      ssoUrl: 'https://idp.example.test/saml/sso',
      entityId: 'https://idp.example.test/saml',
      signingCertificate: 'MIIC-certificat-factice',
      principalType: 'ATTRIBUTE',
      principalAttribute: 'uid',
    }),
    contentType: vnd('identity-provider'),
    status: 201,
  },
  {
    name: 'créer une fédération LDAP',
    method: 'POST',
    path: '/identity-providers',
    body: accessForms.toIdentityProviderCreatePayload({
      ...accessForms.identityProviderDefaults(),
      name: 'Annuaire LDAP',
      type: 'ldap',
      connectionUrl: 'ldaps://ldap.example.test:636',
      usersDn: 'ou=people,dc=example,dc=test',
      bindDn: 'cn=graal,dc=example,dc=test',
      bindCredential: 'valeur-factice-liaison',
      searchScope: 'one',
    }),
    contentType: vnd('identity-provider'),
    status: 201,
  },
  {
    name: 'fournisseur SAML, clé de metadata inconnue',
    method: 'POST',
    path: '/identity-providers',
    body: { name: 'SAML', type: 'saml', metadata: { metadata_url: 'https://idp.test/m', sso: 'x' } },
    contentType: vnd('identity-provider'),
    status: 400,
  },
  {
    name: 'fédération LDAP, liaison refusée par l’annuaire',
    method: 'POST',
    path: '/identity-providers',
    body: {
      name: 'LDAP',
      type: 'ldap',
      client_id: 'cn=graal',
      client_secret: 'valeur-factice-mauvaise',
      metadata: { connection_url: 'ldap://ldap.injoignable.invalid', users_dn: 'dc=x' },
    },
    contentType: vnd('identity-provider'),
    status: 400,
  },
  {
    name: 'modifier la configuration d’une fédération',
    method: 'PATCH',
    path: '/identity-providers/idp_annuaire_ad',
    body: [
      { op: 'replace', path: '/metadata/search_scope', value: 'one' },
      { op: 'add', path: '/client_secret', value: 'valeur-factice-nouvelle-liaison' },
    ],
    contentType: 'application/json-patch+json',
    status: 200,
  },
  {
    name: 'configuration d’une fédération invalide (portée inconnue)',
    method: 'PATCH',
    path: '/identity-providers/idp_annuaire_ad',
    body: [{ op: 'replace', path: '/metadata/search_scope', value: 'base' }],
    contentType: 'application/json-patch+json',
    status: 400,
  },
  {
    name: 'modifier un fournisseur d’identité',
    method: 'PATCH',
    path: '/identity-providers/idp_entra',
    body: [{ op: 'replace', path: '/name', value: 'Entra ID' }],
    contentType: 'application/json-patch+json',
    status: 200,
  },
  {
    name: 'supprimer un fournisseur d’identité',
    method: 'DELETE',
    path: '/identity-providers/idp_entra',
    status: 202,
  },
  // Lot L5 — administration et exécution (`handlers.contract.l5.ts`).
  ...l5Cases(),
  // 2026-10-06 : volet social (#52), espaces rattachés et démarrables (#55), gabarits (#54).
  ...socialCases(),
  // 2026-10-10 : recherche globale (ADR 0043).
  { name: 'recherche globale', method: 'GET', path: '/search', query: 'q=conso', status: 200 },
  // 2026-10-10 : usage CPU et mémoire (ADR 0053).
  {
    name: 'usage d’un espace',
    method: 'GET',
    path: '/workspaces/wks-jupyter-conso/metrics',
    query: 'metric=cpu&from=2026-10-10T09:00:00Z&to=2026-10-10T10:00:00Z',
    status: 200,
  },
  {
    name: 'usage d’un endpoint',
    method: 'GET',
    path: `/projects/${MOCK_PROJECT_ID}/endpoints/ept_prevision_conso/metrics`,
    query: 'metric=memory',
    status: 200,
  },
  // --- sessions interactives (ADR 0042 §5) ---------------------------------------------------
  { name: 'SES liste', method: 'GET', path: '/sessions', accept: 'application/json', status: 200 },
  {
    name: 'SES création',
    method: 'POST',
    path: '/sessions',
    query:
      'workspace_name=exploration&infrastructure_id=inf_graal_run&instance_type=Standard_General_G0_v1&project_id=prj_conso',
    accept: vnd('session'),
    status: 200,
  },
  {
    name: 'SES lecture entière',
    method: 'GET',
    path: '/sessions/ses_exploration',
    accept: vnd('session'),
    status: 200,
  },
  {
    name: 'SES état',
    method: 'GET',
    path: '/sessions/ses_exploration',
    accept: 'application/json',
    status: 200,
  },
  { name: 'SES inconnue', method: 'GET', path: '/sessions/ses_absente', accept: vnd('session'), status: 404 },
  {
    name: 'SES cellule',
    method: 'POST',
    path: '/sessions/ses_exploration',
    body: { code: 'x = 6 * 7\nprint(x)', timeout_seconds: 30 },
    contentType: vnd('sessioncell'),
    accept: vnd('sessionresult'),
    status: 200,
  },
  {
    name: 'SES suppression',
    method: 'DELETE',
    path: '/sessions/ses_exploration',
    accept: 'application/json',
    status: 200,
  },
  // Lot L01 — facturation : moyens de paiement, factures, transactions (`handlers.contract.billing.ts`).
  ...billingCases(),
  ...orchestrationCases(),
  // Alertes d'un job (2026-10-19) : webhooks signés, type ai en 501, derniers envois.
  ...alertsCases(),
  // Lot L08 — passerelle LLM, RAG, assistants, agents gouvernés (`handlers.contract.ai.ts`).
  ...aiCases(),
  // ADR 0095 — le coffre des secrets du locataire (`handlers.contract.secret-store.ts`).
  ...secretStoreCases(),
  // ADR 0114 (KG2e) — le KDC Kerberos géré du locataire (`handlers.contract.kerberos.ts`).
  ...kerberosCases(),
  // ADR 0114 (lot K2) — realms du locataire, identités d'un projet, `kerberos_identity_id` d'une connexion.
  ...kerberosK2Cases(),
  ...scimCases(),
  // Lot L07 : connexions, lignage, qualité, recherche du catalogue, aperçu par étape.
  ...l07Cases(),
  // Pare-feu (2026-11-06) : les flux sortants qu'ouvrent les connexions de tous les projets lus.
  {
    name: 'pare-feu : flux sortants des connexions',
    method: 'GET',
    path: '/connections/egress-flows',
    status: 200,
  },
  ...catalogueCases(),
  // R2.4 — le journal d'audit des actions : filtres serveur et pagination par curseur (`X-Cursor`).
  { name: 'journal d’audit', method: 'GET', path: '/audit/actions', status: 200 },
  {
    name: 'journal d’audit filtré (agents refusés, page suivante)',
    method: 'GET',
    path: '/audit/actions',
    query: 'principal_type=CLIENT&result=DENIED&limit=2&cursor=aud_000',
    status: 200,
  },
  {
    name: 'journal d’audit, curseur illisible',
    method: 'GET',
    path: '/audit/actions',
    query: 'cursor=pas-un-curseur',
    status: 400,
  },
  // P2 « erreurs client » — le rapport d'une erreur vue par la console (first-party, 202 sans corps).
  {
    name: 'rapporter une erreur de la console',
    method: 'POST',
    path: '/client-errors',
    body: {
      kind: 'query',
      message: 'HTTP 500 INTERNAL_ERROR',
      route: '/energie-demo/secrets',
      userAgent: 'Mozilla/5.0',
      traceId: '4bf92f3577b34da6a3ce929d0e0e4736',
      release: '0.1.0',
    },
    contentType: vnd('clienterror'),
    status: 202,
  },
  {
    // Conforme au schéma (une chaîne), refusé par l'API comme par le mock : un message vide.
    name: 'rapport d’erreur au message vide',
    method: 'POST',
    path: '/client-errors',
    body: { kind: 'render', message: ' ' },
    contentType: vnd('clienterror'),
    status: 400,
  },
  // F9.11 — la marque blanche : lue par tout membre, éditée en JSON Patch, refus nommé.
  { name: 'style du locataire', method: 'GET', path: '/style', status: 200 },
  {
    name: 'poser la marque blanche',
    method: 'PATCH',
    path: '/style',
    body: [
      {
        op: 'add',
        path: '/metadata',
        value: { brand_name: 'Énergie Démo', primary_color: tenantColor('0F766E'), login_theme: 'graal' },
      },
    ],
    contentType: 'application/json-patch+json;charset=UTF-8',
    status: 200,
  },
  // F8.8 — double facteur imposable, relu dans le realm.
  { name: 'politique de double facteur', method: 'GET', path: '/mfa-policy', status: 200 },
  {
    name: 'imposer le double facteur aux administrateurs',
    method: 'PUT',
    path: '/mfa-policy',
    body: { policy: 'ADMINS', method: 'OTP' },
    contentType: 'application/vnd.graal.systems.v1.mfa-policy+json',
    status: 200,
  },
  {
    name: 'politique de double facteur absente',
    method: 'PUT',
    path: '/mfa-policy',
    body: {},
    contentType: 'application/vnd.graal.systems.v1.mfa-policy+json',
    status: 400,
  },
  {
    name: 'domaine personnalisé déclaré',
    method: 'PATCH',
    path: '/style',
    body: [{ op: 'add', path: '/metadata', value: { custom_domain: 'console.energie.example' } }],
    contentType: 'application/json-patch+json;charset=UTF-8',
    status: 200,
  },
  {
    name: 'domaine personnalisé → locataire (public)',
    method: 'GET',
    path: '/domains/console.energie.example',
    accept: 'application/json',
    setup: () => seedStyle('energie-demo', { metadata: { custom_domain: 'console.energie.example' } }),
    status: 200,
  },
  {
    name: 'domaine personnalisé → locataire, avec la marque publique',
    method: 'GET',
    path: '/domains/console.energie.example',
    accept: 'application/json',
    setup: () => {
      seedStyle('energie-demo', {
        metadata: {
          custom_domain: 'console.energie.example',
          brand_name: 'Énergie Démo',
          primary_color: `#${'0F766E'}`,
          logo_url: '/api/v1/brand/energie-demo/logo?v=0123456789abcdef',
          internal_note: 'ne sort pas',
        },
      });
    },
    status: 200,
  },
  {
    name: 'logo téléversé',
    method: 'PUT',
    path: '/style/logo',
    contentType: 'image/svg+xml',
    raw: '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1 1"/>',
    status: 200,
  },
  {
    name: 'logo téléversé, type refusé',
    method: 'PUT',
    path: '/style/logo',
    contentType: 'image/gif',
    raw: 'GIF89a',
    status: 415,
  },
  {
    name: 'logo téléversé, trop lourd',
    method: 'PUT',
    path: '/style/logo',
    contentType: 'image/png',
    raw: 'x'.repeat(256 * 1024 + 1),
    status: 400,
  },
  {
    name: 'logo servi publiquement',
    method: 'GET',
    path: '/brand/energie-demo/logo',
    accept: 'image/*',
    setup: () => seedLogo('energie-demo', 'image/svg+xml', '<svg xmlns="http://www.w3.org/2000/svg"/>'),
    status: 200,
  },
  {
    name: 'logo absent',
    method: 'GET',
    path: '/brand/energie-demo/logo',
    accept: 'image/*',
    status: 404,
  },
  {
    name: 'logo retiré',
    method: 'DELETE',
    path: '/style/logo',
    status: 200,
  },
  {
    name: 'domaine personnalisé inconnu',
    method: 'GET',
    path: '/domains/inconnu.example',
    accept: 'application/json',
    status: 404,
  },
  {
    name: 'marque blanche, couleur mal formée',
    method: 'PATCH',
    path: '/style',
    body: [{ op: 'add', path: '/metadata', value: { primary_color: 'teal' } }],
    contentType: 'application/json-patch+json;charset=UTF-8',
    status: 400,
  },
  // F8.10 — acteur et sorte d'accès, et l'export (CSV, JSON) avec les mêmes filtres.
  {
    name: 'journal d’audit, lectures des agents',
    method: 'GET',
    path: '/audit/actions',
    query: 'actor=AGENT&kind=READ',
    status: 200,
  },
  {
    name: 'journal d’audit, acteur inconnu',
    method: 'GET',
    path: '/audit/actions',
    query: 'actor=ROBOT',
    status: 400,
  },
  {
    name: 'export du journal d’audit en JSON',
    method: 'GET',
    path: '/audit/actions/export',
    query: 'format=json&actor=AGENT&kind=WRITE',
    accept: 'application/json',
    status: 200,
  },
  {
    name: 'export du journal d’audit en CSV',
    method: 'GET',
    path: '/audit/actions/export',
    query: 'format=csv&result=DENIED',
    accept: 'text/csv',
    status: 200,
  },
  {
    name: 'export du journal d’audit, format inconnu',
    method: 'GET',
    path: '/audit/actions/export',
    query: 'format=xml',
    status: 400,
  },
];

/**
 * Écarts DU CONTRAT, pas des mocks : sur ces opérations le mock suit le backend réel (c'est ce que
 * la console reçoit), et `merged.yaml` décrit autre chose. Chacun cite la ligne du backend qui le
 * prouve. Le test exige que l'écart soit TOUJOURS là : le jour où le contrat est corrigé (C7), il
 * casse, et l'exception doit disparaître avec lui.
 */
const CONTRACT_DEFECTS: Record<string, { proof: string; symptom: string }> = {
  'créer un job sqoop sur une connexion avec --connect (400)': {
    proof:
      'JobManager#checkOptions lève INVALID_DEFINITION (corps Error, média type error) — merged.yaml ' +
      'déclare le 400 de createJobForProject sans contenu',
    symptom: 'non déclaré (aucun corps)',
  },
  // Aire ML (lot L3) : le mock suit le backend, le contrat décrit autre chose (C7 / C14).
  'métriques de l’expérience': {
    proof:
      'RunMetric.java : `private Long timestamp` — Jackson émet des millisecondes ; merged.yaml déclare ' +
      '`timestamp: {type: string, format: date-time}`',
    symptom: '$[0].timestamp : chaîne attendue, number reçu',
  },
  'métriques du run': {
    proof:
      'RunMetric.java : `private Long timestamp` — Jackson émet des millisecondes ; merged.yaml déclare ' +
      '`timestamp: {type: string, format: date-time}`',
    symptom: '$[0].timestamp : chaîne attendue, number reçu',
  },
  'paramètres du run': {
    proof:
      'RunParam.java : `private String value` (un hyperparamètre MLflow est une chaîne) ; merged.yaml ' +
      'déclare `value: {type: number, format: double}`',
    symptom: '$[0].value : nombre attendu, string reçu',
  },
  'métadonnées de la version': {
    proof:
      'BlobMetadata.java : `private Long size` — Jackson émet un nombre ; common-v100.yaml déclare ' +
      '`size: {type: string}`',
    symptom: '$.size : chaîne attendue, number reçu',
  },
  'lancer un workflow': {
    proof:
      'WorkflowHandler#createRunForWorkflow : 201, média jobrun, corps WorkflowRun — le contrat déclare ' +
      '200, média workflowrun, schéma Workflow',
    symptom: 'média type « application/vnd.graal.systems.v1.jobrun+json » non déclaré',
  },
  'fichiers du bucket': {
    proof:
      'BlobMetadata.java : `private Long size` — Jackson émet un nombre ; common-v100.yaml déclare ' +
      '`size: {type: string}`',
    symptom: 'metadata.size : chaîne attendue, number reçu',
  },
  // Aire Accès (lot L4).
  librairies: {
    proof:
      'BlobMetadata.java : `private Long size` — Jackson émet un nombre ; common-v100.yaml déclare ' +
      '`size: {type: string}`',
    symptom: '$[0].size : chaîne attendue, number reçu',
  },
  'déposer une librairie': {
    proof:
      'BlobMetadata.java : `private Long size` — Jackson émet un nombre ; common-v100.yaml déclare ' +
      '`size: {type: string}`',
    symptom: '$[0].size : chaîne attendue, number reçu',
  },
  'renommer un secret': {
    proof:
      'SecretHandler#updateSecret : `.contentType(Constants.DATA_PROJECT)` — défaut du BACKEND (le contrat ' +
      'déclare secret+json, à juste titre) ; la console lit tout média JSON',
    symptom: 'média type « application/vnd.graal.systems.v1.project+json » non déclaré',
  },
  'remplacer la valeur d’un secret': {
    proof:
      'SecretHandler#updateSecret : `.contentType(Constants.DATA_PROJECT)` — défaut du BACKEND (le contrat ' +
      'déclare secret+json, à juste titre) ; la console lit tout média JSON',
    symptom: 'média type « application/vnd.graal.systems.v1.project+json » non déclaré',
  },
  'arrêter un run de workflow': {
    proof:
      'WorkflowHandler#updateRun : média jobrun, corps WorkflowRun — le contrat déclare le schéma JobRun, ' +
      'qui n’a pas workflow_id',
    symptom: '$.workflow_id : propriété absente du schéma',
  },
  ...L5_CONTRACT_DEFECTS,
  ...SOCIAL_CONTRACT_DEFECTS,
  ...BILLING_CONTRACT_DEFECTS,
  ...L07_CONTRACT_DEFECTS,
  ...ECARTS_CONTRACT_DEFECTS,
  ...MANAGED_WAREHOUSE_CONTRACT_DEFECTS,
  ...DATASTORE_CONTRACT_DEFECTS,
  ...WORKFLOWS_CONTRACT_DEFECTS,
  ...LIAISONS_CONTRACT_DEFECTS,
};

/**
 * `POST /datawarehouses/{id}/queries` (ADR 0020 §5) : au contrat depuis le 2026-10-01
 * (`queryDataWarehouse`). Ses cas sont validés contre le VRAI schéma, comme les autres ; le
 * brouillon de la console et la liste des additions en attente ont disparu avec elle.
 */
const QUERY_CASES: Case[] = [
  {
    name: 'requêter un entrepôt',
    method: 'POST',
    path: `/datawarehouses/${WAREHOUSE}/queries`,
    body: { sql: 'SELECT region, avg(tmoy) FROM temperature_quotidienne GROUP BY region', limit: 3 },
    contentType: vnd('query'),
    status: 200,
  },
  {
    name: 'une écriture est refusée (lecture seule)',
    method: 'POST',
    path: `/datawarehouses/${WAREHOUSE}/queries`,
    body: { sql: 'DELETE FROM temperature_quotidienne', limit: 10 },
    contentType: vnd('query'),
    status: 400,
  },
  {
    name: 'requêter un entrepôt inconnu',
    method: 'POST',
    path: '/datawarehouses/dwh_inconnu/queries',
    body: { sql: 'SELECT 1', limit: 1 },
    contentType: vnd('query'),
    status: 404,
  },
];
CASES.push(...QUERY_CASES);
// 2026-10-23 : écarts avec la console Angular (`handlers.contract.ecarts.ts`).
CASES.push(...ecartsCases());
// 2026-10-28 : entrepôts gérés, ADR 0100 (`handlers.contract.entrepots-geres.ts`).
CASES.push(...managedWarehouseCases());
// 2026-11-14 : magasins gérés non SQL, ADR 0120 (`handlers.contract.magasins.ts`).
CASES.push(...datastoreCases());
// 2026-11-03 : workflows complets, ADR 0102 (`handlers.contract.workflows.ts`).
CASES.push(...workflowsCases());
// 2026-11-05 : connexions liées à un job, ADR 0109 (`handlers.contract.liaisons.ts`).
CASES.push(...liaisonsCases());

function toRequest(item: Case): Request {
  const headers = new Headers({
    'X-Tenant': item.tenant ?? 'energie-demo',
    Accept: item.accept ?? 'application/*+json',
  });
  if (item.contentType) headers.set('Content-Type', item.contentType);
  for (const [name, value] of Object.entries(item.headers ?? {})) headers.set(name, value);
  const url = `${ORIGIN}${API}${item.path}${item.query ? `?${item.query}` : ''}`;
  if (item.parts) {
    const boundary = 'graal-contract-test';
    headers.set('Content-Type', `multipart/form-data; boundary=${boundary}`);
    const body =
      item.parts
        .map(
          (part) =>
            `--${boundary}\r\nContent-Disposition: form-data; name="${part.name}"; filename="${part.filename}"\r\n` +
            `Content-Type: ${part.type}\r\n\r\n${part.content}\r\n`,
        )
        .join('') + `--${boundary}--\r\n`;
    return new Request(url, { method: item.method, headers, body });
  }
  return new Request(url, {
    method: item.method,
    headers,
    ...(item.raw !== undefined
      ? { body: item.raw }
      : item.body === undefined
        ? {}
        : { body: JSON.stringify(item.body) }),
  });
}

/** `/jobs/job_8f2c/runs` correspond-il au gabarit de handler `/jobs/:jobId/runs` ? */
const matchesTemplate = (concrete: string, template: string) => {
  const a = concrete.split('/').filter(Boolean);
  const b = template.split('/').filter(Boolean);
  return a.length === b.length && b.every((part, index) => part.startsWith(':') || part === a[index]);
};

const handlerPaths = (list: RequestHandler[]) =>
  list.map((handler) => {
    const info = handler.info as { method?: unknown; path?: unknown };
    const path = String(info.path ?? '').replace(/^https?:\/\/[^/]+/u, '');
    return { method: String(info.method ?? ''), path: path.startsWith(API) ? path.slice(API.length) : path };
  });

describe('mocks MSW ↔ contrat du backend', () => {
  beforeEach(() => {
    resetDb();
    resetDataDb();
    resetMlDb();
    resetAccessDb();
    resetAdminDb();
    resetWorkloadsDb();
    resetAuditDb();
    resetSocialDb();
    resetBillingDb();
    resetStyleDb();
    resetSecretStoreDb();
    resetKerberosDb();
    resetKerberosK2Db();
    sessionStorage.removeItem('graal.mock.kerberos-k2');
    resetScimDb();
    resetMfaDb();
    resetOrchestrationMock();
    resetAlertsMock();
    resetAiDb();
    resetL07Db();
    resetCatalogueDb();
    resetDatastoreDb();
  });

  // 60 s : balayage SYNCHRONE de tous les handlers contre le contrat. En CI chargée, 5 s ne tenaient plus
  // (pipeline graal-mcp du 2026-10-19). Un orphelin réel le rend toujours rouge.
  it('chaque handler correspond à une opération du contrat', () => {
    const orphans = handlerPaths(handlers())
      .filter(({ method, path }) => !findOperation(method, path, path === '/code' ? 'download' : ''))
      .map(({ method, path }) => `${method} ${path}`);
    expect(orphans).toEqual([]);
  }, 60_000);

  it('chaque handler est exercé par au moins un cas', () => {
    const missing = handlerPaths(handlers())
      .filter(
        ({ method, path }) =>
          !CASES.some((item) => item.method === method && matchesTemplate(item.path, path)) &&
          // `POST /code` rend une archive zip : son corps n'est pas un JSON du contrat.
          !(method === 'POST' && path === '/code'),
      )
      .map(({ method, path }) => `${method} ${path}`);
    expect(missing).toEqual([]);
  });

  it.each(CASES.map((item) => [item.name, item] as const))('%s', async (_name, item) => {
    const operation = findOperation(item.method, item.path, item.query);
    expect(operation, `${item.method} ${item.path} absent du contrat`).toBeDefined();
    // La requête elle-même respecte le contrat : paramètres de query requis présents…
    expect(missingRequiredQuery(operation!.operation, item.query ?? '')).toEqual([]);

    if (item.parts) {
      // Les pièces envoyées sont celles que le contrat déclare (`uploadFile` : `filename` ; lot L08,
      // `uploadRagFile` : `file`) — rien d'autre.
      const schema = requestSchema(operation!.operation, 'multipart/form-data');
      const declared = Object.keys(schema?.properties ?? {});
      expect(declared.length).toBeGreaterThan(0);
      expect(
        [...new Set(item.parts.map((part) => part.name))].filter((name) => !declared.includes(name)),
      ).toEqual([]);
    }
    if (item.body !== undefined && item.contentType) {
      const schema = requestSchema(operation!.operation, item.contentType);
      expect(schema, `corps de requête ${item.contentType} non déclaré`).toBeDefined();
      expect(validate(item.body, schema!, '$requête').join('\n')).toBe('');
    }

    item.setup?.();
    const response = await getResponse(handlers(), toRequest(item));
    expect(response, 'aucun handler ne répond').toBeDefined();
    expect(response!.status).toBe(item.status);
    if (response!.status === 202 || response!.status === 204) return;

    const text = await response!.text();
    // Une création sans corps (`POST /notifications` → 201 vide) : rien à valider de plus.
    if (text === '') return;
    const mediaType = response!.headers.get('Content-Type') ?? '';
    const expected = responseSchema(operation!.operation, response!.status, mediaType);
    // Un corps binaire (`getFile`, `application/octet-stream`) : seul le média type se vérifie.
    const json = /\bjson\b/u.test(mediaType);
    const problems = expected.problem
      ? [expected.problem]
      : expected.schema && json
        ? validate(JSON.parse(text) as unknown, expected.schema)
        : [];

    const defect = CONTRACT_DEFECTS[item.name];
    if (defect) {
      expect(
        problems.join('\n'),
        `écart du contrat corrigé ? retirer l'exception (${defect.proof})`,
      ).toContain(defect.symptom);
      return;
    }
    expect(problems.join('\n')).toBe('');
  });
});
