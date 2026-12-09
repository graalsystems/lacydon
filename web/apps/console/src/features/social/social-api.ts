// SPDX-License-Identifier: Apache-2.0
import { apiFetch, apiRequest } from '@graal/api';
import { infiniteQueryOptions, queryOptions } from '@tanstack/react-query';

/**
 * Volet social (#52, 2026-10-06) — tags `activity` et `follow` du contrat. Appels typés locaux,
 * strictement sur `packages/api/contract/merged.yaml` (même décision que `src/api/contract.ts` : la
 * console n'importe pas le client orval, gitignoré).
 *
 * Le backend (`SocialHandler`, `SocialRestApiConfig`) rend tout en `application/json`, sans
 * prédicat d'`Accept` ni de `Content-Type` : l'`Accept` par défaut du mutator (`application/*+json`)
 * convient, et les corps partent en `application/json` (aucune `resource`).
 *
 * Droits (lecture du backend) : lire, commenter, réagir, suivre = le droit de LECTURE de la
 * ressource ; seul l'auteur modifie ou supprime son commentaire (403 sinon) ; une activité qu'on ne
 * peut pas lire répond 404. La console garde donc ces gestes par `/<type>/read`.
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

/** Segment de chemin de chaque type qu'on suit (`SocialRestApiConfig.FOLLOWABLE`). */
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

/** Le droit de LECTURE qui ouvre les gestes sociaux sur une ressource (`SocialManager`). */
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

/** `{type, id, name?}` tel que `SocialManager#activity` le range dans `data`. */
export type ActivityRef = { type?: string; id?: string; name?: string };
export type ActivityActor = { id?: string; username?: string; firstname?: string; lastname?: string };

/**
 * `data` d'une activité : un document libre au contrat. Ce que le backend y écrit
 * (`SocialManager#activity`, `R2dbcActivityRepositoryAdapterImpl`) : `verb` (`projectcreation`,
 * `jobrun`…), `type`, `target`, `parent`, `actor`, et pour un run `run` ; en mode agrégé, `times`.
 * Tout y est facultatif : un champ absent s'affiche « — », jamais inventé.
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

/** Schéma `Activity`. */
export type ContractActivity = {
  id?: string;
  time?: string;
  data?: ActivityData;
  reaction_count?: ContractReactionCount[];
};
/** Schéma `ReactionCount` (`id` = le nom de la réaction). */
export type ContractReactionCount = { id: string; count?: number };
/** Schéma `Reaction` : le compte ET ceux qui l'ont posée. */
export type ContractReaction = ContractReactionCount & { users?: { id: string; type?: string }[] };
/** Schéma `CommentActivity`. */
export type ContractComment = {
  id?: string;
  comment?: string;
  create_time?: string;
  last_update?: string;
  user_id?: string;
};
/** Schéma `Follow` (son `id` est une addition du 2026-10-06). */
export type ContractFollow = {
  id?: string;
  tenant_id?: string;
  resource?: { id: string; type?: string };
  follower?: { id: string; type?: string };
};
/** Schéma `TimelineCountResponse`. */
export type ContractTimelineSummary = {
  min_date: string;
  max_date: string;
  sum_contributions: number;
  timeline_summary: { date: string; count: number }[];
};

/** Taille d'une page de la timeline (`batch_size`, 1 à 100 au backend). */
export const TIMELINE_BATCH = 20;

export type TimelinePage = { items: ContractActivity[]; cursor: string | undefined };

const enc = encodeURIComponent;

/**
 * `GET /activities` — la timeline d'une ressource. Le curseur voyage dans les DEUX sens en en-tête
 * `X-Cursor` (le contrat le déclare en paramètre d'en-tête de la requête ; la réponse le rend,
 * absent sur la dernière page) : jamais en query.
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

/** 200 et TOUS les commentaires de l'activité, le nouveau compris. */
export const createComment = (activityId: string, comment: string) =>
  apiFetch<ContractComment[]>({
    url: `${activityUrl(activityId)}/comments`,
    method: 'POST',
    data: { comment },
  });

/**
 * `PUT …/comments/{id}` : le contrat déclare un PUT avec le corps `Comment` complet (une seule clé),
 * pas un PATCH — c'est l'exception assumée à la règle « éditions en JSON Patch ». Seul l'auteur.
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

/** Une réaction par utilisateur : en poser une autre REMPLACE la sienne (201), la même ne change rien (200). */
export const react = (activityId: string, reaction: string) =>
  apiFetch<ContractReactionCount[]>({
    url: `${activityUrl(activityId)}/reactions`,
    method: 'POST',
    data: { id: reaction },
  });

/** Retire SA réaction (le `reaction_id` du chemin est le nom de la réaction). */
export const deleteReaction = (activityId: string, reaction: string) =>
  apiFetch<void>({ url: `${activityUrl(activityId)}/reactions/${enc(reaction)}`, method: 'DELETE' });

export const getFollowers = (type: SocialResourceType, id: string, signal?: AbortSignal) =>
  apiFetch<{ id: string; type?: string }[]>({
    url: `/${SEGMENTS[type]}/${enc(id)}/followers`,
    method: 'GET',
    signal,
  });

/** 201 et l'abonnement, 200 s'il existait déjà : rejouable. */
export const follow = (type: SocialResourceType, id: string) =>
  apiFetch<ContractFollow>({ url: `/${SEGMENTS[type]}/${enc(id)}/followers`, method: 'POST' });

/** Ne touche que SA ligne ; 404 si on ne suivait pas. */
export const unfollow = (type: SocialResourceType, id: string) =>
  apiFetch<void>({ url: `/following/${SEGMENTS[type]}/${enc(id)}`, method: 'DELETE' });

/**
 * `GET /users/{id}/following` : ce que l'utilisateur suit, en références `{id, type}` (le backend ne
 * rend que les ressources que l'APPELANT peut lire). Pas de nom : l'écran le résout par type.
 */
export const getUserFollowing = (userId: string, signal?: AbortSignal) =>
  apiFetch<{ id: string; type?: string }[]>({
    url: `/users/${enc(userId)}/following`,
    method: 'GET',
    signal,
  });

/** Un type renvoyé par le backend, ramené aux types connus (sinon `undefined` : affiché tel quel). */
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

/** Une fonction coupée (501) ne se retente pas ; le reste suit la politique de `queries.ts`. */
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

// --- présentation (pur, testé) ---------------------------------------------------------------

/** Les réactions proposées. Le backend accepte tout nom `[A-Za-z0-9_+:-]{1,64}` ; on en propose quatre. */
export const REACTIONS = ['like', 'celebrate', 'insightful', 'eyes'] as const;
export type ReactionName = (typeof REACTIONS)[number];

/** Les verbes que le backend écrit et que la console sait dire ; un autre verbe tombe sur « a agi sur ». */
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

/** Abonnement et désabonnement : `<type>follow` / `<type>unfollow` (`SocialManager#follow`). */
export function followVerb(verb: unknown): { follow: boolean; type: string } | undefined {
  if (typeof verb !== 'string') return undefined;
  const match = /^([a-z]+?)(un)?follow$/u.exec(verb);
  if (!match || verb === 'userfollow') return undefined;
  return { follow: !match[2], type: match[1] ?? '' };
}

/** Le nom à afficher pour l'auteur : prénom nom, sinon identifiant de connexion, sinon id. */
export function actorName(actor: ActivityActor | undefined): string | undefined {
  if (!actor) return undefined;
  const full = [actor.firstname, actor.lastname].filter(Boolean).join(' ').trim();
  return full || actor.username || actor.id;
}

/** Les réactions de l'utilisateur courant (une au plus au backend ; on n'en suppose pas moins). */
export const myReactions = (reactions: ContractReaction[] | undefined, userId: string | undefined) =>
  userId
    ? (reactions ?? [])
        .filter((reaction) => reaction.users?.some((user) => user.id === userId))
        .map((reaction) => reaction.id)
    : [];

/** Compte d'une réaction : celui de la lecture détaillée s'il est là, sinon celui de la timeline. */
export function reactionCount(
  name: string,
  detailed: ContractReaction[] | undefined,
  fromTimeline: ContractReactionCount[] | undefined,
): number {
  const source = detailed ?? fromTimeline ?? [];
  return source.find((reaction) => reaction.id === name)?.count ?? 0;
}

/** Suit-on la ressource ? Les abonnés sont des `{id, type: 'user'}`. */
export const isFollowing = (followers: { id: string }[] | undefined, userId: string | undefined) =>
  Boolean(userId && followers?.some((follower) => follower.id === userId));
