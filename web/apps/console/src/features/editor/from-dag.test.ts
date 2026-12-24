// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { renderTemplate, TEMPLATES } from '@/mocks/lowcode-db';
import { toDag } from './dag';
import act3 from './fixtures/acte3.dag.json';
import connectors from './fixtures/connectors.dag.json';
import mockConsumption from './fixtures/mock-conso.dag.json';
import { DagImportError, fromDag } from './from-dag';
import { checkFlow } from './graph-flow';

/** The example values of a template (those the form offers by default). */
const examples = (name: string, version: string) => {
  const template = TEMPLATES.find((item) => item.name === name && item.version === version)!;
  return { template, values: Object.fromEntries(template.parameters.map((p) => [p.name, p.example])) };
};

describe('fromDag: an engine DAG → the canvas', () => {
  it.each([
    ['acte3', 'conso-regionale', act3],
    ['mock-conso', 'conso-regionale', mockConsumption],
    ['connectors (lot L07)', 'connectors', connectors],
  ])('%s: toDag(fromDag(dag)) returns the same DAG', (_name, id, dag) => {
    const { nodes, edges } = fromDag(dag);
    expect(checkFlow(nodes, edges)).toBeNull();
    expect(toDag(id, nodes, edges)).toEqual(dag);
  });

  it('parameters are rewritten in the syntax that toDag reads back', () => {
    const { nodes, edges } = fromDag(act3);
    const params = Object.fromEntries(nodes.map((node) => [node.id, node.data.params]));
    expect(params['conso']).toMatchObject({
      path: 's3://energie-demo/raw/eco2mix/',
      format: 'parquet',
      structure: 'code_insee_region:str, date:str, consommation:double, eolien:str, nature:str',
    });
    expect(params['temperature']?.format).toBe('csv');
    expect(params['filter']?.condition).toBe("eolien != 'ND' and nature == 'Données définitives'");
    expect(params['join']).toMatchObject({ on: 'code_insee_region, date', how: 'inner' });
    expect(params['agregat']).toMatchObject({
      groupBy: 'code_insee_region, date',
      aggregations: 'mean(consommation), mean(tmoy)',
    });
    expect(params['curated']).toMatchObject({ partitionBy: 'code_insee_region', mode: 'overwrite' });
    // One edge per dependency, in the order of the dependencies (that of the join inputs).
    expect(edges.filter((edge) => edge.target === 'join').map((edge) => edge.source)).toEqual([
      'filter',
      'temperature',
    ]);
  });

  it('nodes are arranged in columns by depth, without overlap', () => {
    const { nodes } = fromDag(act3);
    const at = Object.fromEntries(nodes.map((node) => [node.id, node.position]));
    expect(at['conso']!.x).toBe(at['temperature']!.x);
    expect(at['conso']!.y).not.toBe(at['temperature']!.y);
    expect(at['filter']!.x).toBeGreaterThan(at['conso']!.x);
    expect(at['curated']!.x).toBeGreaterThan(at['agregat']!.x);
  });

  it.each([
    ['filter-parquet-s3', '1.0.0'],
    ['average-per-group-s3', '1.0.0'],
    ['average-per-group-s3', '0.9.0'],
  ])('template %s %s, rendered, opens and goes back through toDag', (name, version) => {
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
    // The S3 references, never values.
    expect(JSON.stringify(again)).toContain('${AWS_ACCESS_KEY_ID}');
  });

  it('a task without a block, a literal key, an unknown dependency: explicit refusal', () => {
    const read = (act3 as { tasks: unknown[] }).tasks[0];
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
    literal.params.connector.options['access_key'] = 'AKIA-FAKE';
    expect(reject({ tasks: [literal] })).toEqual(['conso', 'literalCredentials', 'access_key']);
    expect(reject({ tasks: [{ id: 'f', type: 'filter', dependency: ['absent'], params: {} }] })).toEqual([
      'f',
      'unknownDependency',
      'absent',
    ]);
  });

  it('connectors: each block found again, and a literal secret refused naming the field', () => {
    const { nodes } = fromDag(connectors);
    const types = Object.fromEntries(nodes.map((node) => [node.id, node.data.nodeType]));
    expect(types).toMatchObject({
      clients: 'readSql',
      quality: 'expect',
      warehouse: 'writeTable',
      depot: 'readSftp',
      lac: 'writeHdfs',
      archives: 'readHdfs',
      export_sftp: 'writeSftp',
      api: 'readHttp',
      sas_s3: 'readSas',
      events: 'readJson',
      measurements: 'writeJson',
      cdc_clients: 'readCdc',
      read_iceberg: 'readIceberg',
      mirror: 'writeIceberg',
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
      structuredClone((connectors as unknown as { tasks: Task[] }).tasks.find((task) => task.id === id)!);
    const sql = taskOf('clients');
    sql.params.object['password'] = 'cleartext-password';
    expect(reject({ tasks: [sql] })).toEqual(['clients', 'literalCredentials', 'password']);
    const csvWithoutHeader = taskOf('depot');
    delete csvWithoutHeader.params.object['header'];
    expect(reject({ tasks: [csvWithoutHeader] })).toEqual(['depot', 'badParams', 'header']);
  });
});
