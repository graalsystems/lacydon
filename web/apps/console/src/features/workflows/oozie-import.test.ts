// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { importBody, parseProperties, parseRewrites } from './oozie-import';

describe('import Oozie : saisie texte → corps du contrat', () => {
  it('job.properties : commentaires ignorés, premier séparateur, lignes fautives signalées', () => {
    const { values, invalid } = parseProperties(
      '# commentaire\nnameNode=hdfs://nn:8020\n\njour : 2026-10-29\nfaute\n! autre',
    );
    expect(values).toEqual({ nameNode: 'hdfs://nn:8020', jour: '2026-10-29' });
    expect(invalid).toEqual([5]);
  });

  it('réécritures : « ancien -> nouveau », une flèche par ligne', () => {
    const { values, invalid } = parseRewrites('hdfs://nn:8020/data -> s3a://lac/hdfs/data\nmauvais');
    expect(values).toEqual({ 'hdfs://nn:8020/data': 's3a://lac/hdfs/data' });
    expect(invalid).toEqual([2]);
  });

  it('les tables vides et les champs blancs ne partent pas ; dry_run toujours explicite', () => {
    expect(
      importBody({
        workflowXml: '<workflow-app/>',
        coordinatorXml: ' ',
        properties: {},
        files: {},
        libraries: { 'a.jar': 'lib-1' },
        rewrites: {},
        namePrefix: ' ventes ',
        instanceType: '',
        dryRun: true,
      }),
    ).toEqual({
      workflow_xml: '<workflow-app/>',
      dry_run: true,
      libraries: { 'a.jar': 'lib-1' },
      name_prefix: 'ventes',
    });
  });
});
