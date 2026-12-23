// SPDX-License-Identifier: Apache-2.0
import { apiFetch, apiRequest } from '@graal/api';
import { infiniteQueryOptions, queryOptions } from '@tanstack/react-query';

/**
 * Social panel (#52, 2026-10-06) — `activity` and `follow` tags of the contract. Local typed calls,
 * strictly on `packages/api/contract/merged.yaml` (same decision as `src/api/contract.ts`: the
 * console does not import the orval client, gitignored).
 *
 * The backend (`SocialHandler`, `SocialRestApiConfig`) returns everything as `application/json`, with no
 * `Accept` or `Content-Type` predicate: the mutator's default `Accept` (`application/*+json`)
 * fits, and bodies go out as `application/json` (no `resource`).
 *
 * Permissions (backend's reading): reading, commenting, reacting, following = the READ permission of the
 * resource; only the author edits or deletes their comment (403 otherwise); an activity one
 * cannot read answers 404. The console therefore guards these actions by `/<type>/read`.
 */
export const SOCIAL_RESOURCE_TYPES = [
  'catalog',
  'database',
  'job',
  'project',
  'table',
  'user',
  'workflow',
  'experiment',
  'endpoint',
] as const;
export type SocialResourceType = (typeof SOCIAL_RESOURCE_TYPES)[number];

/** Path segment of each type that can be followed (`SocialRestApiConfig.FOLLOWABLE`). */
const SEGMENTS: Record<SocialResourceType, string> = {
  catalog: 'catalogs',
  database: 'databases',
  job: 'jobs',
  project: 'projects',
  table: 'tables',
  user: 'users',
  workflow: 'workflows',
  experiment: 'experiments',
  endpoint: 'endpoints',
};

/** The READ permission that opens the social actions on a resource (`SocialManager`). */
export const READ_PERMISSION: Record<SocialResourceType, string> = {
  catalog: '/catalog/read',
  database: '/catalog/read',
  job: '/job/read',
  project: '/project/read',
  table: '/catalog/read',
  user: '/user/read',
  workflow: '/workflow/read',
  experiment: '/experiment/read',
  endpoint: '/endpoint/read',
};

/** `{type, id, name?}` as `SocialManager#activity` stores it in `data`. */
export type ActivityRef = { type?: string; id?: string; name?: string };
export type ActivityActor = { id?: string; username?: string; firstname?: string; lastname?: string };

/**
 * `data` of an activity: a free-form document in the contract. What the backend writes in it
 * (`SocialManager#activity`, `R2dbcActivityRepositoryAdapterImpl`): `verb` (`projectcreation`,
 * `jobrun`…), `type`, `target`, `parent`, `actor`, and for a run `run`; in aggregated mode, `times`.
 * Everything there is optional: an absent field shows "—", never made up.
 */
export type ActivityData = {
  verb?: string;
  type?: string;
  target?: ActivityRef;
  parent?: ActivityRef;
  actor?: ActivityActor;
  run?: { id?: string; name?: string };
  times?: number;
  [key: string]: unknown;
};

/** `Activity` schema. */
export type ContractActivity = {
  id?: string;
  time?: string;
  data?: ActivityData;
  reaction_count?: ContractReactionCount[];
};
/** `ReactionCount` schema (`id` = the name of the reaction). */
export type ContractReactionCount = { id: string; count?: number };
/** `Reaction` schema: the count AND those who put it. */
export type ContractReaction = ContractReactionCount & { users?: { id: string; type?: string }[] };
/** `CommentActivity` schema. */
export type ContractComment = {
  id?: string;
  comment?: string;
  create_time?: string;
  last_update?: string;
  user_id?: string;
};
/** `Follow` schema (its `id` is an addition of 2026-10-06). */
export type ContractFollow = {
  id?: string;
  tenant_id?: string;
  resource?: { id: string; type?: string };
  follower?: { id: string; type?: string };
};
/** `TimelineCountResponse` schema. */
export type ContractTimelineSummary = {
  min_date: string;
  max_date: string;
  sum_contributions: number;
  timeline_summary: { date: string; count: number }[];
};

/** Size of a timeline page (`batch_size`, 1 to 100 in the backend). */
export const TIMELINE_BATCH = 20;

export type TimelinePage = { items: ContractActivity[]; cursor: string | undefined };

const enc = encodeURIComponent;

/**
 * `GET /activities` — the timeline of a resource. The cursor travels BOTH ways in the
 * `X-Cursor` header (the contract declares it as a header parameter of the request; the response returns it,
 * absent on the last page): never as a query parameter.
 */
export async function findTimeline(
  resourceType: SocialResourceType,
  resourceId: string,
  cursor: string | undefined,
  signal?: AbortSignal,
): Promise<TimelinePage> {
  const { data, response } = await apiRequest<ContractActivity[]>({
    url: '/activities',
    method: 'GET',
    params: { resource_type: resourceType, resource_id: resourceId, batch_size: TIMELINE_BATCH },
    headers: cursor ? { 'X-Cursor': cursor } : undefined,
    signal,
  });
  return { items: data ?? [], cursor: response.headers.get('X-Cursor') ?? undefined };
}

export const getTimelineSummary = (
  resourceType: SocialResourceType,
  resourceId: string,
  year: number | undefined,
  signal?: AbortSignal,
) =>
  apiFetch<ContractTimelineSummary>({
    url: `/activities/${enc(resourceId)}/summary`,
    method: 'GET',
    params: { resource_type: resourceType, ...(year === undefined ? {} : { year }) },
    signal,
  });

const activityUrl = (activityId: string) => `/activities/${enc(activityId)}`;

export const getComments = (activityId: string, signal?: AbortSignal) =>
  apiFetch<ContractComment[]>({ url: `${activityUrl(activityId)}/comments`, method: 'GET', signal });

/** 200 and ALL the comments of the activity, the new one included. */
export const createComment = (activityId: string, comment: string) =>
  apiFetch<ContractComment[]>({
    url: `${activityUrl(activityId)}/comments`,
    method: 'POST',
    data: { comment },
  });

/**
 * `PUT …/comments/{id}`: the contract declares a PUT with the complete `Comment` body (a single key),
 * not a PATCH — this is the accepted exception to the "edits as JSON Patch" rule. Author only.
 */
export const updateComment = (activityId: string, commentId: string, comment: string) =>
  apiFetch<ContractComment[]>({
    url: `${activityUrl(activityId)}/comments/${enc(commentId)}`,
    method: 'PUT',
    data: { comment },
  });

export const deleteComment = (activityId: string, commentId: string) =>
  apiFetch<void>({ url: `${activityUrl(activityId)}/comments/${enc(commentId)}`, method: 'DELETE' });

export const getReactions = (activityId: string, signal?: AbortSignal) =>
  apiFetch<ContractReaction[]>({ url: `${activityUrl(activityId)}/reactions`, method: 'GET', signal });

/** One reaction per user: putting another REPLACES yours (201), the same one changes nothing (200). */
export const react = (activityId: string, reaction: string) =>
  apiFetch<ContractReactionCount[]>({
    url: `${activityUrl(activityId)}/reactions`,
    method: 'POST',
    data: { id: reaction },
  });

/** Removes ONE'S OWN reaction (the `reaction_id` of the path is the name of the reaction). */
export const deleteReaction = (activityId: string, reaction: string) =>
  apiFetch<void>({ url: `${activityUrl(activityId)}/reactions/${enc(reaction)}`, method: 'DELETE' });

export const getFollowers = (type: SocialResourceType, id: string, signal?: AbortSignal) =>
  apiFetch<{ id: string; type?: string }[]>({
    url: `/${SEGMENTS[type]}/${enc(id)}/followers`,
    method: 'GET',
    signal,
  });

/** 201 and the subscription, 200 if it already existed: replayable. */
export const follow = (type: SocialResourceType, id: string) =>
  apiFetch<ContractFollow>({ url: `/${SEGMENTS[type]}/${enc(id)}/followers`, method: 'POST' });

/** Touches only ONE'S OWN row; 404 if not following. */
export const unfollow = (type: SocialResourceType, id: string) =>
  apiFetch<void>({ url: `/following/${SEGMENTS[type]}/${enc(id)}`, method: 'DELETE' });

/**
 * `GET /users/{id}/following`: what the user follows, as `{id, type}` references (the backend returns
 * only the resources the CALLER can read). No name: the screen resolves it by type.
 */
export const getUserFollowing = (userId: string, signal?: AbortSignal) =>
  apiFetch<{ id: string; type?: string }[]>({
    url: `/users/${enc(userId)}/following`,
    method: 'GET',
    signal,
  });

/** A type returned by the backend, brought back to the known types (otherwise `undefined`: shown as is). */
export const asSocialType = (type: unknown): SocialResourceType | undefined =>
  SOCIAL_RESOURCE_TYPES.find((known) => known === type);

// --- cache -----------------------------------------------------------------------------------

export const socialKeys = {
  timeline: (tenant: string, type: string, id: string) => [tenant, 'social', 'timeline', type, id] as const,
  summary: (tenant: string, type: string, id: string, year: number | undefined) =>
    [tenant, 'social', 'summary', type, id, year ?? 'all'] as const,
  comments: (tenant: string, activityId: string) => [tenant, 'social', 'comments', activityId] as const,
  reactions: (tenant: string, activityId: string) => [tenant, 'social', 'reactions', activityId] as const,
  followers: (tenant: string, type: string, id: string) => [tenant, 'social', 'followers', type, id] as const,
  following: (tenant: string, userId: string) => [tenant, 'social', 'following', userId] as const,
};

/** A disabled feature (501) is not retried; the rest follows the policy of `queries.ts`. */
const noRetryWhenDisabled = (failures: number, error: unknown) =>
  !(typeof error === 'object' && error !== null && (error as { status?: number }).status === 501) &&
  failures < 2;

export const timelineQuery = (tenant: string, type: SocialResourceType, id: string) =>
  infiniteQueryOptions({
    queryKey: socialKeys.timeline(tenant, type, id),
    queryFn: ({ pageParam, signal }) => findTimeline(type, id, pageParam, signal),
    initialPageParam: undefined as string | undefined,
    getNextPageParam: (last) => last.cursor,
    retry: noRetryWhenDisabled,
  });

export const timelineSummaryQuery = (
  tenant: string,
  type: SocialResourceType,
  id: string,
  year: number | undefined,
) =>
  queryOptions({
    queryKey: socialKeys.summary(tenant, type, id, year),
    queryFn: ({ signal }) => getTimelineSummary(type, id, year, signal),
    retry: noRetryWhenDisabled,
  });

export const commentsQuery = (tenant: string, activityId: string) =>
  queryOptions({
    queryKey: socialKeys.comments(tenant, activityId),
    queryFn: ({ signal }) => getComments(activityId, signal),
    retry: noRetryWhenDisabled,
  });

export const reactionsQuery = (tenant: string, activityId: string) =>
  queryOptions({
    queryKey: socialKeys.reactions(tenant, activityId),
    queryFn: ({ signal }) => getReactions(activityId, signal),
    staleTime: 30_000,
    retry: noRetryWhenDisabled,
  });

export const followingQuery = (tenant: string, userId: string) =>
  queryOptions({
    queryKey: socialKeys.following(tenant, userId),
    queryFn: ({ signal }) => getUserFollowing(userId, signal),
    retry: noRetryWhenDisabled,
  });

export const followersQuery = (tenant: string, type: SocialResourceType, id: string) =>
  queryOptions({
    queryKey: socialKeys.followers(tenant, type, id),
    queryFn: ({ signal }) => getFollowers(type, id, signal),
    retry: noRetryWhenDisabled,
  });

// --- presentation (pure, tested) -------------------------------------------------------------

/** The reactions offered. The backend accepts any name `[A-Za-z0-9_+:-]{1,64}`; we offer four. */
export const REACTIONS = ['like', 'celebrate', 'insightful', 'eyes'] as const;
export type ReactionName = (typeof REACTIONS)[number];

/** The verbs the backend writes and the console can say; another verb falls back to "acted on". */
export const KNOWN_VERBS = [
  'projectcreation',
  'projectupdate',
  'projectdeletion',
  'jobcreation',
  'jobupdate',
  'jobdeletion',
  'jobrun',
  'workflowcreation',
  'workflowupdate',
  'workflowdeletion',
  'workflowrun',
  'experimentcreation',
  'experimentupdate',
  'experimentdeletion',
  'endpointcreation',
  'endpointupdate',
  'endpointdeletion',
  'userfollow',
] as const;
export type KnownVerb = (typeof KNOWN_VERBS)[number];

export const knownVerb = (verb: unknown): KnownVerb | undefined =>
  KNOWN_VERBS.find((known) => known === verb);

/** Follow and unfollow: `<type>follow` / `<type>unfollow` (`SocialManager#follow`). */
export function followVerb(verb: unknown): { follow: boolean; type: string } | undefined {
  if (typeof verb !== 'string') return undefined;
  const match = /^([a-z]+?)(un)?follow$/u.exec(verb);
  if (!match || verb === 'userfollow') return undefined;
  return { follow: !match[2], type: match[1] ?? '' };
}

/** The name to show for the author: first and last name, otherwise login, otherwise id. */
export function actorName(actor: ActivityActor | undefined): string | undefined {
  if (!actor) return undefined;
  const full = [actor.firstname, actor.lastname].filter(Boolean).join(' ').trim();
  return full || actor.username || actor.id;
}

/** The reactions of the current user (at most one in the backend; we do not assume so). */
export const myReactions = (reactions: ContractReaction[] | undefined, userId: string | undefined) =>
  userId
    ? (reactions ?? [])
        .filter((reaction) => reaction.users?.some((user) => user.id === userId))
        .map((reaction) => reaction.id)
    : [];

/** Count of a reaction: that of the detailed read if present, otherwise that of the timeline. */
export function reactionCount(
  name: string,
  detailed: ContractReaction[] | undefined,
  fromTimeline: ContractReactionCount[] | undefined,
): number {
  const source = detailed ?? fromTimeline ?? [];
  return source.find((reaction) => reaction.id === name)?.count ?? 0;
}

/** Is the resource followed? The followers are `{id, type: 'user'}`. */
export const isFollowing = (followers: { id: string }[] | undefined, userId: string | undefined) =>
  Boolean(userId && followers?.some((follower) => follower.id === userId));
