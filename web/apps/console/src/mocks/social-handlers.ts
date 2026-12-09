// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse, type JsonBodyType } from 'msw';
import { runtimeEnv } from '@/lib/env';
import { CURRENT_USER, MOCK_PROJECT_ID } from './db';
import { activityData, MOCK_ACTORS, socialDb, type MockActivity } from './social-db';

/**
 * Handlers MSW du volet social (#52) — tags `activity` et `follow` du contrat. Comme
 * `SocialHandler` : corps en `application/json`, curseur de la timeline en en-tête `X-Cursor` (dans
 * les deux sens), réactions et abonnements rejouables (201 quand ça change, 200 sinon), seul l'auteur
 * modifie ou supprime son commentaire (403), une activité ou un abonnement inconnus → 404.
 *
 * `sessionStorage['graal.mock.social-off'] = '1'` (e2e) : le stockage de la timeline est coupé
 * (`system.jdbc-timeline`) — toutes ces routes répondent 501 `feature_disabled`, et la console doit
 * dire « fonction indisponible » sans rougir.
 */
const JSON_HEADERS = { 'Content-Type': 'application/json' };
const ERROR_HEADERS = { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' };
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;

const json = (body: JsonBodyType, status = 200) => HttpResponse.json(body, { status, headers: JSON_HEADERS });
const notFound = (code: string, message: string) =>
  HttpResponse.json({ code, message }, { status: 404, headers: ERROR_HEADERS });
const forbidden = (message: string) =>
  HttpResponse.json({ code: 'UNAUTHORIZED', message }, { status: 403, headers: ERROR_HEADERS });
const badRequest = (code: string, message: string) =>
  HttpResponse.json({ code, message }, { status: 400, headers: ERROR_HEADERS });
const noContent = () => new HttpResponse(null, { status: 204 });

export const socialOff = () =>
  typeof sessionStorage !== 'undefined' && sessionStorage.getItem('graal.mock.social-off') === '1';
const disabled = () =>
  HttpResponse.json(
    { code: 'feature_disabled', message: 'Feature disabled', reason: 'system.jdbc-timeline' },
    { status: 501, headers: ERROR_HEADERS },
  );

/** `SocialRestApiConfig.FOLLOWABLE` : type → segment de chemin. */
const FOLLOWABLE: Record<string, string> = {
  catalog: 'catalogs',
  database: 'databases',
  endpoint: 'endpoints',
  experiment: 'experiments',
  job: 'jobs',
  project: 'projects',
  table: 'tables',
  user: 'users',
  workflow: 'workflows',
};
const TYPES = Object.keys(FOLLOWABLE);
const REACTION = /^[A-Za-z0-9_+:-]{1,64}$/u;
const BATCH_MAX = 100;

const toActivity = (activity: MockActivity) => ({
  id: activity.id,
  time: activity.time,
  data: activityData(activity),
  reaction_count: socialDb.reactions(activity.id).map(({ id, count }) => ({ id, count })),
});

const toComment = (comment: ReturnType<typeof socialDb.comments>[number]) => ({
  id: comment.id,
  comment: comment.comment,
  create_time: comment.create_time,
  last_update: comment.last_update,
  user_id: comment.user_id,
});

const commentsOf = (activityId: string) => socialDb.comments(activityId).map(toComment);

async function body(request: Request): Promise<Record<string, unknown>> {
  const text = await request.text();
  try {
    const parsed: unknown = text ? JSON.parse(text) : {};
    return typeof parsed === 'object' && parsed !== null ? (parsed as Record<string, unknown>) : {};
  } catch {
    return {};
  }
}

const me = CURRENT_USER.id ?? '';
/** Le projet parent d'une ressource suivie, pour ranger l'activité d'abonnement sous lui. */
const parentOf = (type: string) =>
  type === 'job' || type === 'workflow' || type === 'experiment' || type === 'endpoint'
    ? { type: 'project', id: MOCK_PROJECT_ID }
    : undefined;

function followHandlers(type: string, segment: string) {
  return [
    http.get(route(`/${segment}/:id/followers`), ({ params }) => {
      if (socialOff()) return disabled();
      return json(
        socialDb
          .followers(type, String(params['id']))
          .map((item) => ({ id: item.follower_id, type: 'user' })),
      );
    }),
    http.post(route(`/${segment}/:id/followers`), ({ params }) => {
      if (socialOff()) return disabled();
      const id = String(params['id']);
      const { follow, changed } = socialDb.follow(type, id, me);
      if (changed) socialDb.record(`${type}follow`, MOCK_ACTORS.camille, { type, id }, parentOf(type));
      return json(
        {
          id: follow.id,
          tenant_id: 'energie-demo',
          resource: { id, type },
          follower: { id: me, type: 'user' },
        },
        changed ? 201 : 200,
      );
    }),
    http.delete(route(`/following/${segment}/:id`), ({ params }) => {
      if (socialOff()) return disabled();
      const id = String(params['id']);
      if (!socialDb.unfollow(type, id, me))
        return notFound('FOLLOW_NOT_FOUND', `You do not follow the ${type} ${id}`);
      socialDb.record(`${type}unfollow`, MOCK_ACTORS.camille, { type, id }, parentOf(type));
      return noContent();
    }),
  ];
}

export function socialHandlers() {
  return [
    http.get(route('/activities'), ({ request }) => {
      if (socialOff()) return disabled();
      const url = new URL(request.url);
      const type = url.searchParams.get('resource_type') ?? '';
      const id = url.searchParams.get('resource_id') ?? '';
      if (!type || !id) return badRequest('MISSING_PARAMETER', 'Parameter resource_type is mandatory');
      if (!TYPES.includes(type)) return badRequest('WRONG_TYPE_PARAMETER', `resource_type ${type}`);
      const size = Number(url.searchParams.get('batch_size') ?? 20);
      if (!Number.isInteger(size) || size < 1 || size > BATCH_MAX)
        return badRequest('WRONG_TYPE_PARAMETER', 'batch_size');
      let rows = socialDb.timeline(type, id);
      // Le curseur du mock est l'identifiant de la dernière activité rendue ; celui du backend est
      // opaque (`TimelineCursor`), la console ne le lit jamais.
      const cursor = request.headers.get('X-Cursor');
      if (cursor) {
        const position = rows.findIndex((row) => row.id === cursor);
        if (position < 0) return badRequest('WRONG_TYPE_PARAMETER', 'x-cursor');
        rows = rows.slice(position + 1);
      }
      const page = rows.slice(0, size);
      const nextCursor = size < rows.length ? page[page.length - 1]?.id : undefined;
      return HttpResponse.json(page.map(toActivity), {
        headers: { ...JSON_HEADERS, ...(nextCursor ? { 'X-Cursor': nextCursor } : {}) },
      });
    }),

    http.get(route('/activities/:resourceId/summary'), ({ params, request }) => {
      if (socialOff()) return disabled();
      const url = new URL(request.url);
      const type = url.searchParams.get('resource_type') ?? '';
      if (!TYPES.includes(type)) return badRequest('MISSING_PARAMETER', 'resource_type');
      const year = url.searchParams.get('year');
      const days = new Map<string, number>();
      for (const activity of socialDb.timeline(type, String(params['resourceId']))) {
        const day = activity.time.slice(0, 10);
        if (year && !day.startsWith(year)) continue;
        days.set(day, (days.get(day) ?? 0) + 1);
      }
      const sorted = [...days.entries()].sort(([a], [b]) => a.localeCompare(b));
      return json({
        min_date: sorted[0]?.[0] ?? '',
        max_date: sorted[sorted.length - 1]?.[0] ?? '',
        sum_contributions: sorted.reduce((sum, [, count]) => sum + count, 0),
        timeline_summary: sorted.map(([date, count]) => ({ date, count })),
      });
    }),

    http.get(route('/activities/:activityId/reactions'), ({ params }) => {
      if (socialOff()) return disabled();
      const activityId = String(params['activityId']);
      if (!socialDb.activity(activityId)) return notFound('ACTIVITY_NOT_FOUND', 'Unknown activity');
      return json(
        socialDb.reactions(activityId).map(({ id, count, users }) => ({
          id,
          count,
          users: users.map((user) => ({ id: user, type: 'user' })),
        })),
      );
    }),

    http.post(route('/activities/:activityId/reactions'), async ({ params, request }) => {
      if (socialOff()) return disabled();
      const activityId = String(params['activityId']);
      if (!socialDb.activity(activityId)) return notFound('ACTIVITY_NOT_FOUND', 'Unknown activity');
      const reaction = (await body(request))['id'];
      if (typeof reaction !== 'string' || !REACTION.test(reaction.trim()))
        return badRequest('WRONG_TYPE_PARAMETER', 'id');
      const changed = socialDb.react(activityId, me, reaction.trim());
      return json(
        socialDb.reactions(activityId).map(({ id, count }) => ({ id, count })),
        changed ? 201 : 200,
      );
    }),

    http.delete(route('/activities/:activityId/reactions/:reactionId'), ({ params }) => {
      if (socialOff()) return disabled();
      const activityId = String(params['activityId']);
      if (!socialDb.unreact(activityId, me, String(params['reactionId'])))
        return notFound('REACTION_NOT_FOUND', 'Unknown reaction');
      return noContent();
    }),

    http.get(route('/activities/:activityId/comments'), ({ params }) => {
      if (socialOff()) return disabled();
      const activityId = String(params['activityId']);
      if (!socialDb.activity(activityId)) return notFound('ACTIVITY_NOT_FOUND', 'Unknown activity');
      return json(commentsOf(activityId));
    }),

    http.post(route('/activities/:activityId/comments'), async ({ params, request }) => {
      if (socialOff()) return disabled();
      const activityId = String(params['activityId']);
      if (!socialDb.activity(activityId)) return notFound('ACTIVITY_NOT_FOUND', 'Unknown activity');
      const comment = (await body(request))['comment'];
      if (typeof comment !== 'string' || !comment.trim()) return badRequest('MISSING_PARAMETER', 'comment');
      socialDb.addComment(activityId, me, comment.trim());
      return json(commentsOf(activityId));
    }),

    http.put(route('/activities/:activityId/comments/:commentId'), async ({ params, request }) => {
      if (socialOff()) return disabled();
      const activityId = String(params['activityId']);
      const existing = socialDb.comment(activityId, String(params['commentId']));
      if (!existing) return notFound('COMMENT_NOT_FOUND', 'Unknown comment');
      if (existing.user_id !== me) return forbidden('Only the author can edit a comment');
      const comment = (await body(request))['comment'];
      if (typeof comment !== 'string' || !comment.trim()) return badRequest('MISSING_PARAMETER', 'comment');
      socialDb.editComment(existing.id, comment.trim());
      return json(commentsOf(activityId), 201);
    }),

    http.delete(route('/activities/:activityId/comments/:commentId'), ({ params }) => {
      if (socialOff()) return disabled();
      const existing = socialDb.comment(String(params['activityId']), String(params['commentId']));
      if (!existing) return notFound('COMMENT_NOT_FOUND', 'Unknown comment');
      if (existing.user_id !== me) return forbidden('Only the author can delete a comment');
      socialDb.removeComment(existing.id);
      return noContent();
    }),

    // `GET /users/{id}/following` : les ressources suivies, en références `{id, type}`.
    http.get(route('/users/:userId/following'), ({ params }) => {
      if (socialOff()) return disabled();
      return json(
        socialDb
          .following(String(params['userId']))
          .map((item) => ({ id: item.resource_id, type: item.type })),
      );
    }),

    ...Object.entries(FOLLOWABLE)
      // `/users/{id}/followers` existe au contrat ; la console ne s'en sert pas : non servi.
      .filter(([type]) => ['project', 'job', 'workflow'].includes(type))
      .flatMap(([type, segment]) => followHandlers(type, segment)),
  ];
}
