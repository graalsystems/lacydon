// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { runHref, targetHref } from './activity-links';
import {
  actorName,
  followVerb,
  isFollowing,
  knownVerb,
  myReactions,
  reactionCount,
  READ_PERMISSION,
  SOCIAL_RESOURCE_TYPES,
} from './social-api';

describe('social panel — presentation', () => {
  it('each followable type has its read permission (the one `SocialManager` requires)', () => {
    for (const type of SOCIAL_RESOURCE_TYPES) expect(READ_PERMISSION[type]).toMatch(/^\/[a-z]+\/read$/u);
    expect(READ_PERMISSION.table).toBe('/catalog/read');
  });

  it('verbs: known, subscriptions, and nothing invented', () => {
    expect(knownVerb('jobrun')).toBe('jobrun');
    expect(knownVerb('jobexploded')).toBeUndefined();
    expect(followVerb('jobfollow')).toEqual({ follow: true, type: 'job' });
    expect(followVerb('projectunfollow')).toEqual({ follow: false, type: 'project' });
    // `userfollow` is a KNOWN verb ("follows"), not a subscription to a resource.
    expect(followVerb('userfollow')).toBeUndefined();
    expect(followVerb(42)).toBeUndefined();
  });

  it('author: first and last name, otherwise login, otherwise id', () => {
    expect(actorName({ id: 'u1', firstname: 'Claire', lastname: 'Dupont', username: 'claire' })).toBe(
      'Claire Dupont',
    );
    expect(actorName({ id: 'u1', username: 'claire' })).toBe('claire');
    expect(actorName({ id: 'u1' })).toBe('u1');
    expect(actorName(undefined)).toBeUndefined();
  });

  it('reactions: mine, and the detailed count wins over the timeline one', () => {
    const detailed = [
      { id: 'celebrate', count: 2, users: [{ id: 'usr_yanis' }, { id: 'usr_claire' }] },
      { id: 'like', count: 1, users: [{ id: 'usr_camille' }] },
    ];
    expect(myReactions(detailed, 'usr_camille')).toEqual(['like']);
    expect(myReactions(detailed, undefined)).toEqual([]);
    expect(reactionCount('celebrate', detailed, [{ id: 'celebrate', count: 9 }])).toBe(2);
    expect(reactionCount('celebrate', undefined, [{ id: 'celebrate', count: 9 }])).toBe(9);
    expect(reactionCount('eyes', detailed, undefined)).toBe(0);
  });

  it('subscription: I am among the followers, or not', () => {
    expect(isFollowing([{ id: 'usr_camille' }], 'usr_camille')).toBe(true);
    expect(isFollowing([{ id: 'usr_yanis' }], 'usr_camille')).toBe(false);
    expect(isFollowing(undefined, 'usr_camille')).toBe(false);
    expect(isFollowing([{ id: 'usr_camille' }], undefined)).toBe(false);
  });
});

describe('social panel — links of an activity', () => {
  const job = {
    verb: 'jobrun',
    target: { type: 'job', id: 'job_8f2c', name: 'conso' },
    parent: { type: 'project', id: 'prj_conso' },
    run: { id: 'run_1284', name: 'run 1284' },
  };
  it('the target, filed under its project; the run of a jobrun', () => {
    expect(targetHref('energie-demo', job)).toBe('/energie-demo/projects/prj_conso/jobs/job_8f2c');
    expect(runHref('energie-demo', job)).toBe('/energie-demo/projects/prj_conso/jobs/job_8f2c/runs/run_1284');
    expect(targetHref('t', { verb: 'projectupdate', target: { type: 'project', id: 'p' } })).toBe(
      '/t/projects/p',
    );
  });
  it('a deleted resource, without a project or of a type without a screen leads nowhere', () => {
    expect(targetHref('t', { ...job, verb: 'jobdeletion' })).toBeUndefined();
    expect(targetHref('t', { verb: 'jobrun', target: { type: 'job', id: 'j' } })).toBeUndefined();
    expect(targetHref('t', { verb: 'tablefollow', target: { type: 'table', id: 'x' } })).toBeUndefined();
    expect(runHref('t', { ...job, verb: 'workflowrun' })).toBeUndefined();
  });
});
