// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import {
  toWorkspaceEditPayload,
  toWorkspacePayload,
  workspaceDefaults,
  workspaceEditValues,
} from '@/features/admin/workspaces/workspace-forms';
import { templateDefaults, toTemplateValues } from '@/features/editor/templates/template-forms';
import { INSTANCE_TYPES, MOCK_PROJECT_ID } from './db';
import { renderTemplate, TEMPLATES } from './lowcode-db';
import { MOCK_JOB_ID, MOCK_WORKFLOW_ID } from './social-db';

/**
 * Cas du test de contrat pour les trois volets du 2026-10-06 (`handlers.contract.test.ts` les
 * ajoute à `CASES`) : social (#52), espaces de travail rattachés et démarrables (#55), galerie de
 * gabarits et actions low-code (#54). Les corps de requête sortent des MÊMES encodeurs que les écrans
 * (formulaires de l'espace, du gabarit) : ce que la console envoie est validé contre le contrat.
 */
export type SocialCase = {
  name: string;
  method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';
  path: string;
  query?: string;
  body?: unknown;
  contentType?: string;
  headers?: Record<string, string>;
  status: number;
};

const JSON_TYPE = 'application/json';
const vnd = (resource: string) => `application/vnd.graal.systems.v1.${resource}+json`;
const CATALOGS = {
  instanceTypes: INSTANCE_TYPES.map((type) => ({ value: type.id, label: type.id })),
  infrastructures: [{ value: 'inf_graal_run', label: 'graal-run' }],
  projects: [{ value: MOCK_PROJECT_ID, label: 'conso-regionale' }],
};
const MEAN = TEMPLATES.find((item) => item.name === 'moyenne-par-groupe-s3' && item.version === '1.0.0')!;

export function socialCases(): SocialCase[] {
  const project = `resource_type=project&resource_id=${MOCK_PROJECT_ID}`;
  const meanValues = toTemplateValues(MEAN.parameters, templateDefaults(MEAN.name, MEAN.parameters));
  return [
    // --- volet social (#52) ------------------------------------------------------------------
    {
      name: 'S timeline du projet',
      method: 'GET',
      path: '/activities',
      query: `${project}&batch_size=20`,
      status: 200,
    },
    {
      name: 'S timeline, page suivante (X-Cursor)',
      method: 'GET',
      path: '/activities',
      query: `${project}&batch_size=5`,
      headers: { 'X-Cursor': 'act-0005' },
      status: 200,
    },
    {
      name: 'S timeline d’un job',
      method: 'GET',
      path: '/activities',
      query: `resource_type=job&resource_id=${MOCK_JOB_ID}`,
      status: 200,
    },
    {
      name: 'S résumé des contributions',
      method: 'GET',
      path: `/activities/${MOCK_PROJECT_ID}/summary`,
      query: 'resource_type=project',
      status: 200,
    },
    {
      name: 'S réactions d’une activité',
      method: 'GET',
      path: '/activities/act-0001/reactions',
      status: 200,
    },
    {
      name: 'S réagir',
      method: 'POST',
      path: '/activities/act-0002/reactions',
      body: { id: 'like' },
      contentType: JSON_TYPE,
      status: 201,
    },
    {
      name: 'S retirer sa réaction',
      method: 'DELETE',
      path: '/activities/act-0003/reactions/like',
      status: 204,
    },
    { name: 'S commentaires', method: 'GET', path: '/activities/act-0001/comments', status: 200 },
    {
      name: 'S commenter',
      method: 'POST',
      path: '/activities/act-0001/comments',
      body: { comment: 'Vu, merci.' },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'S modifier son commentaire',
      method: 'PUT',
      path: '/activities/act-0001/comments/cmt-0002',
      body: { comment: 'Merci : le partitionnement a fait le travail.' },
      contentType: JSON_TYPE,
      status: 201,
    },
    {
      name: 'S modifier le commentaire d’un autre',
      method: 'PUT',
      path: '/activities/act-0001/comments/cmt-0001',
      body: { comment: 'Pas le mien.' },
      contentType: JSON_TYPE,
      status: 403,
    },
    {
      name: 'S supprimer son commentaire',
      method: 'DELETE',
      path: '/activities/act-0001/comments/cmt-0002',
      status: 204,
    },
    {
      name: 'S fil personnel',
      method: 'GET',
      path: '/activities',
      query: 'resource_type=user&resource_id=usr_camille',
      status: 200,
    },
    {
      name: 'S abonnements d’un utilisateur',
      method: 'GET',
      path: '/users/usr_camille/following',
      status: 200,
    },
    {
      name: 'S abonnés du projet',
      method: 'GET',
      path: `/projects/${MOCK_PROJECT_ID}/followers`,
      status: 200,
    },
    { name: 'S abonnés d’un job', method: 'GET', path: `/jobs/${MOCK_JOB_ID}/followers`, status: 200 },
    {
      name: 'S abonnés d’un workflow',
      method: 'GET',
      path: `/workflows/${MOCK_WORKFLOW_ID}/followers`,
      status: 200,
    },
    // Camille suit déjà son projet : rejouer rend 200 et l'abonnement existant.
    {
      name: 'S suivre le projet (déjà suivi)',
      method: 'POST',
      path: `/projects/${MOCK_PROJECT_ID}/followers`,
      status: 200,
    },
    { name: 'S suivre un job', method: 'POST', path: `/jobs/${MOCK_JOB_ID}/followers`, status: 201 },
    {
      name: 'S suivre un workflow',
      method: 'POST',
      path: `/workflows/${MOCK_WORKFLOW_ID}/followers`,
      status: 201,
    },
    {
      name: 'S ne plus suivre le projet',
      method: 'DELETE',
      path: `/following/projects/${MOCK_PROJECT_ID}`,
      status: 204,
    },
    {
      name: 'S ne plus suivre un job',
      method: 'DELETE',
      path: `/following/jobs/${MOCK_JOB_ID}`,
      status: 404,
    },
    {
      name: 'S ne plus suivre un workflow',
      method: 'DELETE',
      path: `/following/workflows/${MOCK_WORKFLOW_ID}`,
      status: 404,
    },
    // --- espaces de travail (#55) ------------------------------------------------------------
    {
      name: 'W créer un espace rattaché à un projet',
      method: 'POST',
      path: '/workspaces',
      body: toWorkspacePayload({
        ...workspaceDefaults('vscode', CATALOGS, MOCK_PROJECT_ID),
        name: 'vscode-projet',
      }),
      contentType: vnd('workspace'),
      status: 201,
    },
    {
      name: 'W rattacher un espace libre',
      method: 'PATCH',
      path: '/workspaces/wks-vscode-pipelines',
      body: toJsonPatch(
        { name: 'vscode-pipelines' },
        toWorkspaceEditPayload(
          { name: 'vscode-pipelines' },
          { ...workspaceEditValues({ name: 'vscode-pipelines' }), project: MOCK_PROJECT_ID },
        ),
      ),
      contentType: 'application/json-patch+json',
      status: 200,
    },
    {
      name: 'W démarrer un espace',
      method: 'POST',
      path: '/workspaces/wks-vscode-pipelines/start',
      status: 202,
    },
    { name: 'W arrêter un espace', method: 'POST', path: '/workspaces/wks-jupyter-conso/stop', status: 202 },
    {
      name: 'W démarrer un espace inconnu',
      method: 'POST',
      path: '/workspaces/wks-inconnu/start',
      status: 404,
    },
    {
      name: 'W arrêter un espace inconnu',
      method: 'POST',
      path: '/workspaces/wks-inconnu/stop',
      status: 404,
    },
    // --- galerie de gabarits et actions low-code (#54) ----------------------------------------
    { name: 'G gabarits', method: 'GET', path: '/templates', status: 200 },
    { name: 'G versions d’un gabarit', method: 'GET', path: `/templates/${MEAN.name}/versions`, status: 200 },
    {
      name: 'G métadonnées d’une version',
      method: 'GET',
      path: `/templates/${MEAN.name}/versions/1.0.0`,
      status: 200,
    },
    {
      name: 'G rendre un gabarit',
      method: 'POST',
      path: `/renders/${MEAN.name}/versions/1.0.0`,
      body: meanValues,
      contentType: JSON_TYPE,
      status: 201,
    },
    { name: 'G actions sur un DAG', method: 'GET', path: '/tasks/actions', status: 200 },
    {
      name: 'G vérifier le DAG d’un gabarit',
      method: 'POST',
      path: '/tasks/actions',
      body: {
        type: 'verify',
        language: 'pyspark',
        dag: (renderTemplate(MEAN, meanValues) as { dag: unknown }).dag,
      },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'G vérifier un DAG',
      method: 'POST',
      path: '/tasks/actions',
      body: { type: 'verify', language: 'pyspark', dag: { id: 'x', tasks: [] } },
      contentType: JSON_TYPE,
      status: 400,
    },
  ];
}

/**
 * Écarts DU CONTRAT sur ces volets (le mock suit le backend). Les huit relevés par la console sont
 * comblés au contrat le 2026-10-06 (`fix/contrat-social-lowcode`, ajouts seuls) : `Follow.resource`
 * couvre les neuf types suivis (`FollowedResource`), le 404 du volet social est déclaré, les gabarits
 * déclarent leur corps (`LowCodeTemplateMetadata`, `DagUnverified`), et `applyTask` déclare
 * `application/json` (rapport) et `application/zip` (archive) en 200, l'`Error` en 400.
 */
export const SOCIAL_CONTRACT_DEFECTS: Record<string, { proof: string; symptom: string }> = {};
