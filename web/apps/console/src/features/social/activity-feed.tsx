// SPDX-License-Identifier: Apache-2.0
import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import {
  ChevronsDownIcon,
  EyeIcon,
  LightbulbIcon,
  MessageSquareIcon,
  PartyPopperIcon,
  PencilIcon,
  RefreshCwIcon,
  ThumbsUpIcon,
  Trash2Icon,
  type LucideIcon,
} from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { z } from 'zod';
import { currentUserQuery } from '@/api/queries';
import {
  classifyError,
  errorDetail,
  ResourceForm,
  ResourceState,
  usePermission,
  type ResourceRef,
} from '@/components/patterns';
import { Avatar, AvatarFallback } from '@/components/ui/avatar';
import { Button } from '@/components/ui/button';
import { OwnerName } from '@/features/admin/shared/owner';
import { formatRelative } from '@/lib/format';
import { cn } from '@/lib/utils';
import { runHref, targetHref } from './activity-links';
import { socialFailureMessage } from './social-messages';
import {
  actorName,
  commentsQuery,
  createComment,
  deleteComment,
  deleteReaction,
  followVerb,
  knownVerb,
  myReactions,
  react,
  reactionCount,
  reactionsQuery,
  REACTIONS,
  READ_PERMISSION,
  socialKeys,
  timelineQuery,
  updateComment,
  type ContractActivity,
  type ContractComment,
  type ReactionName,
  type SocialResourceType,
} from './social-api';

/**
 * Fil d'activité d'une ressource (#52) — `GET /activities?resource_type=&resource_id=`, curseur
 * `X-Cursor` (« Charger plus », comme le journal d'audit des actions). Chaque activité porte ses
 * réactions (une par utilisateur : en choisir une autre remplace la sienne, la re-cliquer la retire)
 * et ses commentaires (seul l'auteur modifie ou supprime le sien).
 *
 * Ce n'est pas un tableau (pas de `ResourceListPage`) : un fil se lit de haut en bas, une ligne n'a
 * pas de colonnes. Ses ÉTATS, eux, sont ceux des patterns (`ResourceState`) : chargement, vide,
 * sans droit, coupé (501 → « fonction indisponible », sans rouge), erreur.
 *
 * Droits : lire, réagir et commenter = le droit de LECTURE de la ressource du fil
 * (`READ_PERMISSION`, `SocialManager`) ; sans lui, rien n'est cliquable.
 */
export function ActivityFeed({
  tenantId,
  type,
  id,
  testId = 'activity-feed',
}: {
  tenantId: string;
  type: SocialResourceType;
  id: string;
  testId?: string;
}) {
  const { t } = useTranslation();
  const timeline = useInfiniteQuery(timelineQuery(tenantId, type, id));
  const me = useQuery(currentUserQuery(tenantId));
  const resource: ResourceRef = { type, id };
  const access = usePermission(READ_PERMISSION[type], resource);

  if (timeline.isPending) return <ResourceState kind="loading" rows={5} />;
  if (timeline.error)
    return (
      <ResourceState
        kind={classifyError(timeline.error)}
        detail={errorDetail(timeline.error)}
        error={timeline.error}
        {...(classifyError(timeline.error) === 'unavailable'
          ? { description: t('social.feed.unavailable') }
          : {})}
      />
    );
  const items = timeline.data?.pages.flatMap((page) => page.items) ?? [];
  if (items.length === 0)
    return (
      <ResourceState
        kind="empty"
        title={t('social.feed.empty.title')}
        description={t('social.feed.empty.description')}
      />
    );

  return (
    <div className="space-y-3" data-testid={testId}>
      <div className="flex items-center justify-end gap-2">
        <Button
          variant="ghost"
          size="sm"
          onClick={() => void timeline.refetch()}
          disabled={timeline.isRefetching}
          data-testid={`${testId}-refresh`}
        >
          <RefreshCwIcon />
          {t('common.refresh')}
        </Button>
      </div>
      <ol className="space-y-2" aria-label={t('social.feed.label')}>
        {items.map((activity) => (
          <ActivityItem
            key={activity.id}
            tenantId={tenantId}
            activity={activity}
            userId={me.data?.id}
            canAct={access.allowed}
          />
        ))}
      </ol>
      {timeline.hasNextPage && (
        <div className="flex justify-center">
          <Button
            variant="outline"
            size="sm"
            disabled={timeline.isFetchingNextPage}
            onClick={() => void timeline.fetchNextPage()}
            data-testid={`${testId}-more`}
          >
            <ChevronsDownIcon />
            {t('social.feed.loadMore')}
          </Button>
        </div>
      )}
    </div>
  );
}

const initials = (name: string) =>
  name
    .split(/[\s._-]+/u)
    .filter(Boolean)
    .slice(0, 2)
    .map((part) => part[0]?.toUpperCase() ?? '')
    .join('') || '?';

/** La phrase d'une activité : « Camille Martin a lancé le job conso-regionale-daily ». */
function Sentence({ tenantId, activity }: { tenantId: string; activity: ContractActivity }) {
  const { t } = useTranslation();
  const data = activity.data;
  const verb = knownVerb(data?.verb);
  const followed = verb ? undefined : followVerb(data?.verb);
  const targetName = data?.target?.name ?? data?.target?.id ?? '—';
  const href = targetHref(tenantId, data);
  const run = runHref(tenantId, data);
  const phrase = verb
    ? t(`social.verbs.${verb}`)
    : followed
      ? t(followed.follow ? 'social.followVerbs.follow' : 'social.followVerbs.unfollow', {
          type: t(`social.types.${typeKey(followed.type)}`),
        })
      : t('social.verbs.fallback', { type: t(`social.types.${typeKey(data?.type ?? data?.target?.type)}`) });
  return (
    <p className="text-control text-muted-foreground">
      <span className="font-medium text-foreground">
        {actorName(data?.actor) ?? t('social.feed.platform')}
      </span>{' '}
      {phrase}{' '}
      {href ? (
        <Link to={href} className="font-mono text-xs text-signal-text underline underline-offset-2">
          {targetName}
        </Link>
      ) : (
        <span className="font-mono text-xs text-foreground">{targetName}</span>
      )}
      {data?.run?.name && (
        <>
          {' '}
          {run ? (
            <Link to={run} className="font-mono text-2xs text-muted-foreground underline underline-offset-2">
              {data.run.name}
            </Link>
          ) : (
            <span className="font-mono text-2xs text-muted-foreground">{data.run.name}</span>
          )}
        </>
      )}
      {typeof data?.times === 'number' && data.times > 1 && (
        <span className="ml-1 font-mono text-2xs">{t('social.feed.times', { count: data.times })}</span>
      )}
    </p>
  );
}

const TYPE_KEYS = [
  'project',
  'job',
  'workflow',
  'experiment',
  'endpoint',
  'catalog',
  'database',
  'table',
  'user',
] as const;
type TypeKey = (typeof TYPE_KEYS)[number] | 'resource';
const typeKey = (type: unknown): TypeKey => TYPE_KEYS.find((known) => known === type) ?? 'resource';

function ActivityItem({
  tenantId,
  activity,
  userId,
  canAct,
}: {
  tenantId: string;
  activity: ContractActivity;
  userId: string | undefined;
  canAct: boolean;
}) {
  const { i18n } = useTranslation();
  const [open, setOpen] = useState(false);
  const activityId = activity.id ?? '';
  const name = actorName(activity.data?.actor) ?? '?';
  return (
    <li
      className="rounded-xl border bg-surface-1 px-4 py-3"
      data-testid={`activity-${activityId}`}
      data-verb={activity.data?.verb ?? ''}
    >
      <div className="flex items-start gap-3">
        <Avatar size="sm" className="mt-0.5">
          <AvatarFallback className="text-2xs">{initials(name)}</AvatarFallback>
        </Avatar>
        <div className="min-w-0 flex-1 space-y-2">
          <div className="flex flex-wrap items-baseline justify-between gap-x-3 gap-y-1">
            <Sentence tenantId={tenantId} activity={activity} />
            {activity.time && (
              <time
                dateTime={activity.time}
                className="font-mono text-2xs whitespace-nowrap text-muted-foreground"
              >
                {formatRelative(new Date(activity.time), new Date(), i18n.language)}
              </time>
            )}
          </div>
          <Reactions
            tenantId={tenantId}
            activity={activity}
            userId={userId}
            canAct={canAct}
            commentsOpen={open}
            onToggleComments={() => setOpen((value) => !value)}
          />
          {open && <Comments tenantId={tenantId} activityId={activityId} userId={userId} canAct={canAct} />}
        </div>
      </div>
    </li>
  );
}

const REACTION_ICONS: Record<ReactionName, LucideIcon> = {
  like: ThumbsUpIcon,
  celebrate: PartyPopperIcon,
  insightful: LightbulbIcon,
  eyes: EyeIcon,
};

function Reactions({
  tenantId,
  activity,
  userId,
  canAct,
  commentsOpen,
  onToggleComments,
}: {
  tenantId: string;
  activity: ContractActivity;
  userId: string | undefined;
  canAct: boolean;
  commentsOpen: boolean;
  onToggleComments: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const activityId = activity.id ?? '';
  const detailed = useQuery({ ...reactionsQuery(tenantId, activityId), enabled: Boolean(activityId) });
  const mine = myReactions(detailed.data, userId);
  const toggle = useMutation({
    mutationFn: async (name: ReactionName) => {
      if (mine.includes(name)) await deleteReaction(activityId, name);
      else await react(activityId, name);
    },
    onSuccess: () => queryClient.invalidateQueries({ queryKey: socialKeys.reactions(tenantId, activityId) }),
    onError: (error) => toast.error(socialFailureMessage(t, error, 'react')),
  });
  return (
    <div className="flex flex-wrap items-center gap-1" data-testid={`activity-${activityId}-reactions`}>
      {REACTIONS.map((name) => {
        const Icon = REACTION_ICONS[name];
        const count = reactionCount(name, detailed.data, activity.reaction_count);
        const pressed = mine.includes(name);
        return (
          <Button
            key={name}
            variant="ghost"
            size="sm"
            className={cn(
              'h-7 gap-1 px-2 text-2xs',
              pressed && 'bg-signal-subtle text-signal-text hover:bg-signal-subtle',
            )}
            aria-pressed={pressed}
            aria-label={t('social.reactions.label', { reaction: t(`social.reactions.names.${name}`), count })}
            title={t(`social.reactions.names.${name}`)}
            disabled={!canAct || !userId || toggle.isPending || detailed.isPending}
            onClick={() => toggle.mutate(name)}
            data-testid={`activity-${activityId}-react-${name}`}
          >
            <Icon className="size-3.5" aria-hidden />
            {count > 0 && <span className="font-mono tabular-nums">{count}</span>}
          </Button>
        );
      })}
      <Button
        variant="ghost"
        size="sm"
        className="h-7 gap-1 px-2 text-2xs"
        aria-expanded={commentsOpen}
        onClick={onToggleComments}
        data-testid={`activity-${activityId}-comments-toggle`}
      >
        <MessageSquareIcon className="size-3.5" aria-hidden />
        {commentsOpen ? t('social.comments.hide') : t('social.comments.show')}
      </Button>
    </div>
  );
}

/**
 * Un commentaire : non vide, 2 000 caractères au plus. Le champ de MODIFICATION porte un autre nom
 * (`commentEdit`) que celui de saisie : deux formulaires ouverts n'ont pas le même `id` de champ.
 */
const commentSchema = (field: string) =>
  z.object({
    [field]: z
      .custom<string>((value) => typeof value === 'string' && value.trim() !== '', 'required')
      .refine((value) => value.trim().length <= 2_000, 'tooLong'),
  });

function Comments({
  tenantId,
  activityId,
  userId,
  canAct,
}: {
  tenantId: string;
  activityId: string;
  userId: string | undefined;
  canAct: boolean;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const comments = useQuery(commentsQuery(tenantId, activityId));
  // Le formulaire de saisie repart vide après chaque envoi : on le remonte.
  const [composer, setComposer] = useState(0);
  // Chaque écriture rend TOUS les commentaires de l'activité : on les pose dans le cache tels quels.
  const store = (list: ContractComment[]) =>
    queryClient.setQueryData(socialKeys.comments(tenantId, activityId), list);
  const fields = [
    {
      name: 'comment',
      kind: 'textarea' as const,
      label: t('social.comments.label'),
      rows: 2,
      wide: true,
      required: true,
    },
  ];

  return (
    <div className="space-y-3 border-t pt-3" data-testid={`activity-${activityId}-comments`}>
      {comments.isPending ? (
        <ResourceState kind="loading" rows={2} className="p-0" />
      ) : comments.error ? (
        <ResourceState kind={classifyError(comments.error)} className="py-3" />
      ) : (comments.data ?? []).length === 0 ? (
        <p className="text-2xs text-muted-foreground">{t('social.comments.empty')}</p>
      ) : (
        <ul className="space-y-2">
          {(comments.data ?? []).map((comment) => (
            <CommentItem
              key={comment.id}
              tenantId={tenantId}
              activityId={activityId}
              comment={comment}
              mine={Boolean(userId && comment.user_id === userId)}
              onChanged={store}
            />
          ))}
        </ul>
      )}
      {canAct && (
        <ResourceForm
          key={composer}
          mode="create"
          schema={commentSchema('comment')}
          fields={fields}
          initialValues={{ comment: '' }}
          toPayload={(values) => String(values['comment'] ?? '').trim()}
          onCreate={async (payload) => {
            try {
              store(await createComment(activityId, payload as string));
              setComposer((value) => value + 1);
            } catch (error) {
              // Le toast le dit, traduit ; relancer ferait répéter le bandeau du formulaire.
              toast.error(socialFailureMessage(t, error, 'comment'));
            }
          }}
          submitLabel={t('social.comments.submit')}
          testId={`activity-${activityId}-comment-form`}
        />
      )}
    </div>
  );
}

function CommentItem({
  tenantId,
  activityId,
  comment,
  mine,
  onChanged,
}: {
  tenantId: string;
  activityId: string;
  comment: ContractComment;
  mine: boolean;
  onChanged: (list: ContractComment[]) => void;
}) {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const [editing, setEditing] = useState(false);
  const commentId = comment.id ?? '';
  const remove = useMutation({
    mutationFn: () => deleteComment(activityId, commentId),
    onSuccess: async () => {
      toast.success(t('social.comments.deleted'));
      await queryClient.invalidateQueries({ queryKey: socialKeys.comments(tenantId, activityId) });
    },
    onError: (error) => toast.error(socialFailureMessage(t, error, 'deleteComment')),
  });
  const edited = comment.last_update && comment.create_time && comment.last_update !== comment.create_time;
  return (
    <li className="rounded-lg bg-surface-2 px-3 py-2" data-testid={`comment-${commentId}`}>
      <div className="flex items-baseline justify-between gap-2 text-2xs text-muted-foreground">
        <span className="font-medium text-foreground">
          <OwnerName tenantId={tenantId} owner={comment.user_id} />
        </span>
        <span className="inline-flex items-center gap-1">
          {comment.create_time && (
            <time dateTime={comment.create_time} className="font-mono">
              {formatRelative(new Date(comment.create_time), new Date(), i18n.language)}
            </time>
          )}
          {edited && <span>{t('social.comments.edited')}</span>}
          {/* Seul l'auteur modifie ou supprime son commentaire (403 sinon) : les gestes n'existent pas pour les autres. */}
          {mine && !editing && (
            <>
              <Button
                variant="ghost"
                size="icon-sm"
                aria-label={t('social.comments.edit')}
                onClick={() => setEditing(true)}
                data-testid={`comment-${commentId}-edit`}
              >
                <PencilIcon />
              </Button>
              <Button
                variant="ghost"
                size="icon-sm"
                aria-label={t('social.comments.delete')}
                disabled={remove.isPending}
                onClick={() => remove.mutate()}
                data-testid={`comment-${commentId}-delete`}
              >
                <Trash2Icon />
              </Button>
            </>
          )}
        </span>
      </div>
      {editing ? (
        <div className="pt-2">
          <ResourceForm
            mode="create"
            schema={commentSchema('commentEdit')}
            fields={[
              {
                name: 'commentEdit',
                kind: 'textarea',
                label: t('social.comments.label'),
                rows: 2,
                wide: true,
              },
            ]}
            initialValues={{ commentEdit: comment.comment ?? '' }}
            toPayload={(values) => String(values['commentEdit'] ?? '').trim()}
            onCreate={async (payload) => {
              try {
                onChanged(await updateComment(activityId, commentId, payload as string));
                toast.success(t('social.comments.saved'));
                setEditing(false);
              } catch (error) {
                toast.error(socialFailureMessage(t, error, 'editComment'));
              }
            }}
            submitLabel={t('social.comments.save')}
            onCancel={() => setEditing(false)}
            testId={`comment-${commentId}-form`}
          />
        </div>
      ) : (
        <p className="pt-1 text-control whitespace-pre-wrap text-foreground">{comment.comment}</p>
      )}
    </li>
  );
}
