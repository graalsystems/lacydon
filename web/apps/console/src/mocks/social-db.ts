// SPDX-License-Identifier: Apache-2.0
/**
 * État MSW du volet social (#52) : activités, commentaires, réactions et abonnements, aux formes du
 * contrat (`Activity`, `CommentActivity`, `Reaction`, `Follow`), validées par
 * `handlers.contract.test.ts`.
 *
 * Comme `SocialManager` : la timeline d'une ressource SE CALCULE (cible, parent ou ancêtre de
 * l'activité = la ressource), une réaction par utilisateur et par activité, seul l'auteur modifie ou
 * supprime son commentaire. L'horloge est celle des fixtures (`NOW`) : les captures sont stables.
 */
import { JOBS, NOW, PROJECT as PROJECT_NAME } from '@/features/design-lab/fixtures';
import { CURRENT_USER, MOCK_PROJECT_ID, OTHER_USERS } from './db';

const MINUTE = 60_000;
const HOUR = 60 * MINUTE;
const DAY = 24 * HOUR;
const at = (offsetMs: number) => new Date(NOW.getTime() + offsetMs).toISOString();

export const MOCK_JOB_ID = JOBS[0]!.id;
export const MOCK_WORKFLOW_ID = 'wf_conso_daily';
const PROJECT = { type: 'project', id: MOCK_PROJECT_ID, name: PROJECT_NAME } as const;

type Ref = { type: string; id: string; name?: string };
type Actor = { id: string; username?: string; firstname?: string; lastname?: string };

export type MockActivity = {
  id: string;
  time: string;
  verb: string;
  actor: Actor | null;
  target: Ref;
  parent?: Ref;
  extra?: Record<string, unknown>;
};
export type MockComment = {
  id: string;
  activity_id: string;
  user_id: string;
  comment: string;
  create_time: string;
  last_update: string;
};
export type MockFollow = { id: string; type: string; resource_id: string; follower_id: string };

const CAMILLE: Actor = {
  id: CURRENT_USER.id!,
  username: CURRENT_USER.username!,
  firstname: CURRENT_USER.firstname!,
  lastname: CURRENT_USER.lastname!,
};
const YANIS: Actor = {
  id: OTHER_USERS[0]!.id!,
  username: OTHER_USERS[0]!.username!,
  firstname: OTHER_USERS[0]!.firstname!,
  lastname: OTHER_USERS[0]!.lastname!,
};
const CLAIRE: Actor = {
  id: 'usr_claire',
  username: 'claire.dupont',
  firstname: 'Claire',
  lastname: 'Dupont',
};

function seedActivities(): MockActivity[] {
  const job = { type: 'job', id: MOCK_JOB_ID, name: JOBS[0]!.name };
  const ingest = { type: 'job', id: JOBS[1]!.id, name: JOBS[1]!.name };
  const workflow = { type: 'workflow', id: MOCK_WORKFLOW_ID, name: 'conso-quotidien' };
  const items: MockActivity[] = [
    {
      id: 'act-0001',
      time: at(-25 * MINUTE),
      verb: 'jobrun',
      actor: CAMILLE,
      target: job,
      parent: PROJECT,
      extra: { run: { id: 'run_1284', name: 'conso-regionale-daily #1284' } },
    },
    { id: 'act-0002', time: at(-2 * HOUR), verb: 'jobupdate', actor: YANIS, target: job, parent: PROJECT },
    {
      id: 'act-0003',
      time: at(-5 * HOUR),
      verb: 'workflowrun',
      actor: CLAIRE,
      target: workflow,
      parent: PROJECT,
      extra: { run: { id: 'wfr_conso_42', name: 'conso-quotidien #42' } },
    },
    { id: 'act-0004', time: at(-DAY), verb: 'jobfollow', actor: CLAIRE, target: job, parent: PROJECT },
    {
      id: 'act-0005',
      time: at(-2 * DAY),
      verb: 'workflowcreation',
      actor: CAMILLE,
      target: workflow,
      parent: PROJECT,
    },
    {
      id: 'act-0006',
      time: at(-3 * DAY),
      verb: 'jobcreation',
      actor: YANIS,
      target: ingest,
      parent: PROJECT,
    },
    { id: 'act-0007', time: at(-4 * DAY), verb: 'projectupdate', actor: CAMILLE, target: PROJECT },
  ];
  // Une traîne plus ancienne : de quoi tenir plus d'une page (`batch_size` = 20) et éprouver le curseur.
  for (let index = 0; index < 18; index += 1)
    items.push({
      id: `act-${String(100 + index).padStart(4, '0')}`,
      time: at(-(5 + index) * DAY),
      verb: 'jobrun',
      actor: index % 2 === 0 ? CAMILLE : YANIS,
      target: index % 3 === 0 ? ingest : job,
      parent: PROJECT,
      extra: { run: { id: `run_${1200 - index}`, name: `run #${1200 - index}` } },
    });
  items.push({
    id: 'act-9999',
    time: at(-30 * DAY),
    verb: 'projectcreation',
    actor: CAMILLE,
    target: PROJECT,
  });
  return items;
}

const seedComments = (): MockComment[] => [
  {
    id: 'cmt-0001',
    activity_id: 'act-0001',
    user_id: YANIS.id,
    comment: 'Le run de 6 h passe enfin sous les cinq minutes.',
    create_time: at(-20 * MINUTE),
    last_update: at(-20 * MINUTE),
  },
  {
    id: 'cmt-0002',
    activity_id: 'act-0001',
    user_id: CAMILLE.id,
    comment: 'Merci : le partitionnement par région a fait le gros du travail.',
    create_time: at(-15 * MINUTE),
    last_update: at(-15 * MINUTE),
  },
];

/** `activité → (utilisateur → réaction)` : une seule par utilisateur. */
const seedReactions = (): Record<string, Record<string, string>> => ({
  'act-0001': { [YANIS.id]: 'celebrate', [CLAIRE.id]: 'celebrate' },
  'act-0003': { [CAMILLE.id]: 'like' },
});

/** Camille suit son projet (le créateur suit, comme au backend) ; Claire suit le job. */
const seedFollows = (): MockFollow[] => [
  { id: 'fol-0001', type: 'project', resource_id: MOCK_PROJECT_ID, follower_id: CAMILLE.id },
  { id: 'fol-0002', type: 'project', resource_id: MOCK_PROJECT_ID, follower_id: YANIS.id },
  { id: 'fol-0003', type: 'job', resource_id: MOCK_JOB_ID, follower_id: CLAIRE.id },
];

type State = {
  activities: MockActivity[];
  comments: MockComment[];
  reactions: Record<string, Record<string, string>>;
  follows: MockFollow[];
  sequence: number;
};

const fresh = (): State => ({
  activities: seedActivities(),
  comments: seedComments(),
  reactions: seedReactions(),
  follows: seedFollows(),
  sequence: 0,
});

let state = fresh();

export function resetSocialDb(): void {
  state = fresh();
}

const next = (prefix: string) => {
  state.sequence += 1;
  return `${prefix}-${String(5000 + state.sequence)}`;
};

/** Instant d'un geste de la session : après `NOW`, croissant (les captures restent ordonnées). */
const stamp = () => at(state.sequence * 1000);

/** `Activity.data` comme `SocialManager#activity` le range. */
export function activityData(activity: MockActivity): Record<string, unknown> {
  return {
    verb: activity.verb,
    type: activity.target.type,
    target: activity.target,
    ...(activity.parent ? { parent: { type: activity.parent.type, id: activity.parent.id } } : {}),
    ...(activity.actor ? { actor: activity.actor } : {}),
    ...(activity.extra ?? {}),
  };
}

export const socialDb = {
  /**
   * Timeline : l'activité vise la ressource, ou l'a pour parent ; la plus récente d'abord. Pour un
   * UTILISATEUR (`SocialManager`) : aussi ses propres gestes et l'activité de ce qu'il suit.
   */
  timeline(type: string, id: string) {
    const concerns = (activity: MockActivity, kind: string, key: string) =>
      (activity.target.type === kind && activity.target.id === key) ||
      (activity.parent?.type === kind && activity.parent.id === key);
    const followed = type === 'user' ? state.follows.filter((item) => item.follower_id === id) : [];
    return state.activities
      .filter(
        (activity) =>
          concerns(activity, type, id) ||
          (type === 'user' &&
            (activity.actor?.id === id ||
              followed.some((item) => concerns(activity, item.type, item.resource_id)))),
      )
      .sort((a, b) => b.time.localeCompare(a.time) || b.id.localeCompare(a.id));
  },
  activity: (id: string) => state.activities.find((activity) => activity.id === id),
  record(verb: string, actor: Actor, target: Ref, parent?: Ref) {
    state.sequence += 1;
    const activity: MockActivity = {
      id: next('act'),
      time: stamp(),
      verb,
      actor,
      target,
      ...(parent ? { parent } : {}),
    };
    state.activities.unshift(activity);
    return activity;
  },

  /** `[{id, count, users}]` ; ordre stable (nom). */
  reactions(activityId: string) {
    const byUser = state.reactions[activityId] ?? {};
    const names = [...new Set(Object.values(byUser))].sort();
    return names.map((name) => {
      const users = Object.entries(byUser)
        .filter(([, reaction]) => reaction === name)
        .map(([user]) => user)
        .sort();
      return { id: name, count: users.length, users };
    });
  },
  /** Pose (ou remplace) la réaction de l'utilisateur ; `changed` faux si c'était déjà la sienne. */
  react(activityId: string, userId: string, reaction: string) {
    const byUser = (state.reactions[activityId] ??= {});
    const changed = byUser[userId] !== reaction;
    byUser[userId] = reaction;
    return changed;
  },
  unreact(activityId: string, userId: string, reaction: string) {
    const byUser = state.reactions[activityId];
    if (byUser?.[userId] !== reaction) return false;
    delete byUser[userId];
    return true;
  },

  comments: (activityId: string) =>
    state.comments
      .filter((comment) => comment.activity_id === activityId)
      .sort((a, b) => a.create_time.localeCompare(b.create_time)),
  comment: (activityId: string, commentId: string) =>
    state.comments.find((comment) => comment.activity_id === activityId && comment.id === commentId),
  addComment(activityId: string, userId: string, comment: string) {
    state.sequence += 1;
    const created = stamp();
    state.comments.push({
      id: next('cmt'),
      activity_id: activityId,
      user_id: userId,
      comment,
      create_time: created,
      last_update: created,
    });
  },
  editComment(commentId: string, comment: string) {
    const found = state.comments.find((item) => item.id === commentId);
    if (!found) return;
    state.sequence += 1;
    found.comment = comment;
    found.last_update = stamp();
  },
  removeComment(commentId: string) {
    state.comments = state.comments.filter((item) => item.id !== commentId);
  },

  following: (userId: string) => state.follows.filter((item) => item.follower_id === userId),
  followers: (type: string, id: string) =>
    state.follows.filter((item) => item.type === type && item.resource_id === id),
  follow(type: string, id: string, userId: string): { follow: MockFollow; changed: boolean } {
    const existing = state.follows.find(
      (item) => item.type === type && item.resource_id === id && item.follower_id === userId,
    );
    if (existing) return { follow: existing, changed: false };
    const created = { id: next('fol'), type, resource_id: id, follower_id: userId };
    state.follows.push(created);
    return { follow: created, changed: true };
  },
  unfollow(type: string, id: string, userId: string) {
    const before = state.follows.length;
    state.follows = state.follows.filter(
      (item) => !(item.type === type && item.resource_id === id && item.follower_id === userId),
    );
    return state.follows.length < before;
  },
};

export const MOCK_ACTORS = { camille: CAMILLE, yanis: YANIS, claire: CLAIRE };
