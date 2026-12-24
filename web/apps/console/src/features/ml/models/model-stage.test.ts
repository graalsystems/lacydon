// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import type { ContractModelVersion } from './model-api';
import {
  hasRunLink,
  isModelStage,
  nextVersionName,
  productionVersion,
  stageTransition,
  versionOrigin,
  versionStage,
  withStage,
} from './model-stage';

const version = (
  id: string,
  name: string,
  stage?: string,
  created = '2026-09-20T10:00:00Z',
): ContractModelVersion => ({
  id,
  name,
  created,
  ...(stage === undefined ? {} : { metadata: { stage, run_id: `run_${id}` } }),
});

describe('stage of a version — `metadata.stage`', () => {
  it('read case-insensitively; missing or unknown → None', () => {
    expect(versionStage(version('a', '1', 'Production'))).toBe('Production');
    expect(versionStage(version('a', '1', 'staging'))).toBe('Staging');
    expect(versionStage(version('a', '1', 'quarantaine'))).toBe('None');
    expect(versionStage(version('a', '1'))).toBe('None');
    expect(versionStage(undefined)).toBe('None');
    expect(isModelStage('Archived')).toBe(true);
    expect(isModelStage('archived')).toBe(false);
  });

  it('changing stage = a JSON Patch on /metadata/stage (add if the version had nothing)', () => {
    const versions = [version('v1', '1', 'Staging'), version('v2', '2')];
    expect(stageTransition(versions, 'v1', 'Production', false)).toEqual([
      { versionId: 'v1', operations: [{ op: 'replace', path: '/metadata/stage', value: 'Production' }] },
    ]);
    expect(stageTransition(versions, 'v2', 'Staging', false)).toEqual([
      { versionId: 'v2', operations: [{ op: 'add', path: '/metadata', value: { stage: 'Staging' } }] },
    ]);
    // Already at the right stage: no request. Unknown version: nothing.
    expect(stageTransition(versions, 'v1', 'Staging', true)).toEqual([]);
    expect(stageTransition(versions, 'v9', 'Staging', true)).toEqual([]);
  });

  it('promoting to Production archives the other production versions (if requested)', () => {
    const versions = [
      version('v1', '1', 'Archived'),
      version('v2', '2', 'Production'),
      version('v3', '3', 'Staging'),
      version('v4', '4', 'Production'),
    ];
    const patches = stageTransition(versions, 'v3', 'Production', true);
    expect(patches.map((patch) => patch.versionId)).toEqual(['v3', 'v2', 'v4']);
    expect(patches[1]?.operations).toEqual([{ op: 'replace', path: '/metadata/stage', value: 'Archived' }]);
    expect(stageTransition(versions, 'v3', 'Production', false).map((patch) => patch.versionId)).toEqual([
      'v3',
    ]);
    // Towards another stage, the toggle does not apply.
    expect(stageTransition(versions, 'v3', 'Archived', true).map((patch) => patch.versionId)).toEqual(['v3']);
  });

  it('withStage keeps the rest of metadata (source run, source)', () => {
    expect(withStage(version('v1', '1', 'None'), 'Staging').metadata).toEqual({
      stage: 'Staging',
      run_id: 'run_v1',
    });
  });
});

describe('source run and numbers', () => {
  it('the link to the run requires project, experiment and run', () => {
    const complete = versionOrigin({
      metadata: { run_id: 'run_gbr', experiment_id: 'exp_1', project_id: 'prj_conso', source: 's3://b/m/2/' },
    });
    expect(complete).toEqual({
      runId: 'run_gbr',
      experimentId: 'exp_1',
      projectId: 'prj_conso',
      source: 's3://b/m/2/',
    });
    expect(hasRunLink(complete)).toBe(true);
    const partial = versionOrigin({ metadata: { run_id: 'run_gbr', project_id: 42 } });
    expect(partial).toEqual({ runId: 'run_gbr' });
    expect(hasRunLink(partial)).toBe(false);
    expect(versionOrigin(undefined)).toEqual({});
  });

  it('next number: the largest numeric one + 1, like the MLflow facade; otherwise 1', () => {
    expect(nextVersionName([version('a', '1'), version('b', '2'), version('c', 'rc')])).toBe('3');
    expect(nextVersionName([version('a', '10'), version('b', '9')])).toBe('11');
    expect(nextVersionName([version('a', 'rc')])).toBe('1');
    expect(nextVersionName([])).toBe('1');
  });

  it('version in production: the most recent if there are several', () => {
    expect(
      productionVersion([
        version('v1', '1', 'Production', '2026-09-20T10:00:00Z'),
        version('v2', '2', 'Production', '2026-09-22T10:00:00Z'),
        version('v3', '3', 'Staging', '2026-09-23T10:00:00Z'),
      ])?.id,
    ).toBe('v2');
    expect(productionVersion([version('v1', '1', 'Archived')])).toBeUndefined();
  });
});
