// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { renderTemplate, TEMPLATES } from '@/mocks/lowcode-db';
import { toDag } from './dag';
import acte3 from './fixtures/acte3.dag.json';
import connecteurs from './fixtures/connecteurs.dag.json';
import mockConso from './fixtures/mock-conso.dag.json';
import { DagImportError, fromDag } from './from-dag';
import { checkFlow } from './graph-flow';

/** Les valeurs d'exemple d'un gabarit (celles que le formulaire propose d'office). */
const examples = (name: string, version: string) => {
  const template = TEMPLATES.find((item) => item.name === name && item.version === version)!;
  return { template, values: Object.fromEntries(template.parameters.map((p) => [p.name, p.example])) };
};

describe('fromDag : un DAG du moteur → le canevas', () => {
  it.each([
    ['acte3', 'conso-regionale', acte3],
    ['mock-conso', 'conso-regionale', mockConso],
    ['connecteurs (lot L07)', 'connecteurs', connecteurs],
  ])('%s : toDag(fromDag(dag)) rend le même DAG', (_name, id, dag) => {
    const { nodes, edges } = fromDag(dag);
    expect(checkFlow(nodes, edges)).toBeNull();
    expect(toDag(id, nodes, edges)).toEqual(dag);
  });

  it('les paramètres sont réécrits dans la syntaxe que relit toDag', () => {
    const { nodes, edges } = fromDag(acte3);
    const params = Object.fromEntries(nodes.map((node) => [node.id, node.data.params]));
    expect(params['conso']).toMatchObject({
      path: 's3://energie-demo/raw/eco2mix/',
      format: 'parquet',
      structure: 'code_insee_region:str, date:str, consommation:double, eolien:str, nature:str',
    });
    expect(params['temperature']?.format).toBe('csv');
    expect(params['filtre']?.condition).toBe("eolien != 'ND' and nature == 'Données définitives'");
    expect(params['jointure']).toMatchObject({ on: 'code_insee_region, date', how: 'inner' });
    expect(params['agregat']).toMatchObject({
      groupBy: 'code_insee_region, date',
      aggregations: 'mean(consommation), mean(tmoy)',
    });
    expect(params['curated']).toMatchObject({ partitionBy: 'code_insee_region', mode: 'overwrite' });
    // Une arête par dépendance, dans l'ordre des dépendances (celui des entrées de la jointure).
    expect(edges.filter((edge) => edge.target === 'jointure').map((edge) => edge.source)).toEqual([
      'filtre',
      'temperature',
    ]);
  });

  it('les nœuds sont rangés en colonnes par profondeur, sans chevauchement', () => {
    const { nodes } = fromDag(acte3);
    const at = Object.fromEntries(nodes.map((node) => [node.id, node.position]));
    expect(at['conso']!.x).toBe(at['temperature']!.x);
    expect(at['conso']!.y).not.toBe(at['temperature']!.y);
    expect(at['filtre']!.x).toBeGreaterThan(at['conso']!.x);
    expect(at['curated']!.x).toBeGreaterThan(at['agregat']!.x);
  });

  it.each([
    ['filtrer-parquet-s3', '1.0.0'],
    ['moyenne-par-groupe-s3', '1.0.0'],
    ['moyenne-par-groupe-s3', '0.9.0'],
  ])('le gabarit %s %s, rendu, s’ouvre et repasse par toDag', (name, version) => {
    const { template, values } = examples(name, version);
    const outcome = renderTemplate(template, values);
    expect('dag' in outcome).toBe(true);
    const dag = (outcome as { dag: { tasks: { id: string; type: string }[] } }).dag;
    const { nodes, edges } = fromDag(dag);
    expect(checkFlow(nodes, edges)).toBeNull();
    const again = toDag(name, nodes, edges);
    expect(again.tasks.map((task) => [task.id, task.type])).toEqual(
      dag.tasks.map((task) => [task.id, task.type]),
    );
    // Les références S3, jamais des valeurs.
    expect(JSON.stringify(again)).toContain('${AWS_ACCESS_KEY_ID}');
  });

  it('une tâche sans boîte, une clé littérale, une dépendance inconnue : refus nommé', () => {
    const read = (acte3 as { tasks: unknown[] }).tasks[0];
    const reject = (dag: unknown) => {
      try {
        fromDag(dag);
      } catch (error) {
        return error instanceof DagImportError ? [error.taskId, error.reason, error.detail] : ['?'];
      }
      return ['accepté'];
    };
    expect(reject({ tasks: [] })).toEqual(['', 'notADag', '']);
    expect(
      reject({ tasks: [read, { id: 'tri', type: 'order', dependency: ['conso'], params: {} }] }),
    ).toEqual(['tri', 'unsupportedTask', 'order']);
    const literal = structuredClone(read) as { params: { connector: { options: Record<string, string> } } };
    literal.params.connector.options['access_key'] = 'AKIA-FAUX';
    expect(reject({ tasks: [literal] })).toEqual(['conso', 'literalCredentials', 'access_key']);
    expect(reject({ tasks: [{ id: 'f', type: 'filter', dependency: ['absent'], params: {} }] })).toEqual([
      'f',
      'unknownDependency',
      'absent',
    ]);
  });

  it('connecteurs : chaque boîte retrouvée, et un secret littéral refusé en nommant le champ', () => {
    const { nodes } = fromDag(connecteurs);
    const types = Object.fromEntries(nodes.map((node) => [node.id, node.data.nodeType]));
    expect(types).toMatchObject({
      clients: 'readSql',
      qualite: 'expect',
      entrepot: 'writeTable',
      depot: 'readSftp',
      lac: 'writeHdfs',
      archives: 'readHdfs',
      export_sftp: 'writeSftp',
      api: 'readHttp',
      sas_s3: 'readSas',
      evenements: 'readJson',
      mesures: 'writeJson',
      cdc_clients: 'readCdc',
      lecture_iceberg: 'readIceberg',
      miroir: 'writeIceberg',
    });
    const reject = (dag: unknown) => {
      try {
        fromDag(dag);
      } catch (error) {
        return error instanceof DagImportError ? [error.taskId, error.reason, error.detail] : ['?'];
      }
      return ['accepté'];
    };
    type Task = { id: string; params: { object: Record<string, unknown> } };
    const taskOf = (id: string): Task =>
      structuredClone((connecteurs as unknown as { tasks: Task[] }).tasks.find((task) => task.id === id)!);
    const sql = taskOf('clients');
    sql.params.object['password'] = 'mot-de-passe-en-clair';
    expect(reject({ tasks: [sql] })).toEqual(['clients', 'literalCredentials', 'password']);
    const csvWithoutHeader = taskOf('depot');
    delete csvWithoutHeader.params.object['header'];
    expect(reject({ tasks: [csvWithoutHeader] })).toEqual(['depot', 'badParams', 'header']);
  });
});
