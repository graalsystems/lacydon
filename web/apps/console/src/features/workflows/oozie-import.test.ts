// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { importBody, parseProperties, parseRewrites } from './oozie-import';

describe('Oozie import: text input → contract body', () => {
  it('job.properties: comments ignored, first separator, faulty lines flagged', () => {
    const { values, invalid } = parseProperties(
      '# comment\nnameNode=hdfs://nn:8020\n\nday : 2026-10-29\nfaute\n! other',
    );
    expect(values).toEqual({ nameNode: 'hdfs://nn:8020', day: '2026-10-29' });
    expect(invalid).toEqual([5]);
  });

  it('rewrites: “old -> new”, one arrow per line', () => {
    const { values, invalid } = parseRewrites('hdfs://nn:8020/data -> s3a://lac/hdfs/data\nmauvais');
    expect(values).toEqual({ 'hdfs://nn:8020/data': 's3a://lac/hdfs/data' });
    expect(invalid).toEqual([2]);
  });

  it('empty tables and blank fields are not sent; dry_run always explicit', () => {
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
