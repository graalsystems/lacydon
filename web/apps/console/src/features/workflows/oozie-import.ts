// SPDX-License-Identifier: Apache-2.0
/**
 * Import Oozie (ADR 0105, lot H5) : `POST /projects/{projectId}/imports/oozie`. Les champs saisis en texte
 * (`job.properties`, réécritures de chemins, bibliothèques) deviennent les tables du contrat ; le traducteur et ses refus
 * sont côté graal-api, la console n'interprète aucun XML.
 */
import { apiFetch } from '@graal/api';

export type OozieImported = { name?: string; type?: string; id?: string; created?: boolean; node?: string };
export type OozieUntranslated = { node?: string; type?: string; reason?: string };
export type OozieImportReport = {
  dry_run?: boolean;
  workflow?: OozieImported;
  jobs?: OozieImported[];
  schedule?: string;
  timezone?: string;
  untranslated?: OozieUntranslated[];
  unresolved?: string[];
  missing?: string[];
  actions?: number;
  translated_actions?: number;
};

export type OozieImportInput = {
  workflow_xml: string;
  coordinator_xml?: string;
  properties?: Record<string, string>;
  files?: Record<string, string>;
  libraries?: Record<string, string>;
  path_rewrites?: Record<string, string>;
  name_prefix?: string;
  instance_type?: string;
  identity_id?: string;
  dry_run: boolean;
};

/**
 * Lignes `clé=valeur` (format de `job.properties`) : `#` et `!` commencent un commentaire, les lignes vides sont
 * ignorées, le premier `=` (ou `:`) sépare, les blancs autour sont retirés. Une ligne sans séparateur est rendue en
 * erreur (son numéro), jamais ignorée en silence.
 */
export function parseProperties(text: string): { values: Record<string, string>; invalid: number[] } {
  const values: Record<string, string> = {};
  const invalid: number[] = [];
  text.split(/\r?\n/u).forEach((raw, index) => {
    const line = raw.trim();
    if (line === '' || line.startsWith('#') || line.startsWith('!')) return;
    const at = line.search(/[=:]/u);
    if (at <= 0) {
      invalid.push(index + 1);
      return;
    }
    values[line.slice(0, at).trim()] = line.slice(at + 1).trim();
  });
  return { values, invalid };
}

/** Lignes `ancien préfixe -> nouveau préfixe` (réécriture des chemins hdfs:// vers s3a://, plan de la copie H3). */
export function parseRewrites(text: string): { values: Record<string, string>; invalid: number[] } {
  const values: Record<string, string> = {};
  const invalid: number[] = [];
  text.split(/\r?\n/u).forEach((raw, index) => {
    const line = raw.trim();
    if (line === '' || line.startsWith('#')) return;
    const parts = line.split('->');
    const from = parts[0]?.trim() ?? '';
    const to = parts[1]?.trim() ?? '';
    if (parts.length !== 2 || from === '' || to === '') {
      invalid.push(index + 1);
      return;
    }
    values[from] = to;
  });
  return { values, invalid };
}

const nonEmpty = <T extends object>(value: T): T | undefined =>
  Object.keys(value).length > 0 ? value : undefined;

/** Le corps du contrat : les tables vides ne partent pas. */
export function importBody(input: {
  workflowXml: string;
  coordinatorXml: string;
  properties: Record<string, string>;
  files: Record<string, string>;
  libraries: Record<string, string>;
  rewrites: Record<string, string>;
  namePrefix: string;
  instanceType: string;
  identityId?: string;
  dryRun: boolean;
}): OozieImportInput {
  const body: OozieImportInput = { workflow_xml: input.workflowXml, dry_run: input.dryRun };
  if (input.coordinatorXml.trim() !== '') body.coordinator_xml = input.coordinatorXml;
  const properties = nonEmpty(input.properties);
  if (properties) body.properties = properties;
  const files = nonEmpty(input.files);
  if (files) body.files = files;
  const libraries = nonEmpty(input.libraries);
  if (libraries) body.libraries = libraries;
  const rewrites = nonEmpty(input.rewrites);
  if (rewrites) body.path_rewrites = rewrites;
  if (input.namePrefix.trim() !== '') body.name_prefix = input.namePrefix.trim();
  if (input.instanceType !== '') body.instance_type = input.instanceType;
  if (input.identityId) body.identity_id = input.identityId;
  return body;
}

export const importOozie = (projectId: string, body: OozieImportInput) =>
  apiFetch<OozieImportReport>({
    url: `/projects/${encodeURIComponent(projectId)}/imports/oozie`,
    method: 'POST',
    data: body,
  });
