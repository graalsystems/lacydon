// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { BellIcon, BellOffIcon, BellRingIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { currentUserQuery } from '@/api/queries';
import { Can, classifyError } from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { Spinner } from '@/components/ui/spinner';
import { Tooltip, TooltipContent, TooltipTrigger } from '@/components/ui/tooltip';
import { socialFailureMessage } from './social-messages';
import {
  follow,
  followersQuery,
  isFollowing,
  READ_PERMISSION,
  socialKeys,
  unfollow,
  type SocialResourceType,
} from './social-api';

/**
 * "Follow" a resource (project, job, workflow…) — `POST /<resources>/{id}/followers`, and
 * `DELETE /following/<resources>/{id}` to unfollow. Following means seeing its activity in
 * ONE'S OWN timeline (`SocialManager`: a user's timeline includes what they follow).
 *
 * Permission: that of READING the resource (`READ_PERMISSION`). The button stays visible and greyed without it
 * (`Can mode="disable"`, it says why). Social panel disabled (501): the button stays, inert, with
 * "feature unavailable" — a disabled feature is shown, it does not disappear.
 */
export function FollowButton({
  tenantId,
  type,
  id,
  name,
}: {
  tenantId: string;
  type: SocialResourceType;
  id: string;
  name: string;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const me = useQuery(currentUserQuery(tenantId));
  const followers = useQuery(followersQuery(tenantId, type, id));
  const following = isFollowing(followers.data, me.data?.id);
  const count = followers.data?.length ?? 0;

  const toggle = useMutation({
    mutationFn: async () => {
      if (following) await unfollow(type, id);
      else await follow(type, id);
    },
    onSuccess: async () => {
      toast.success(
        following ? t('social.follow.unfollowed', { name }) : t('social.follow.followed', { name }),
      );
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: socialKeys.followers(tenantId, type, id) }),
        // The subscription writes an activity (`<type>follow`): the timeline shows it.
        queryClient.invalidateQueries({ queryKey: [tenantId, 'social', 'timeline'] }),
        // … and changes the "Following" list of the profile.
        queryClient.invalidateQueries({ queryKey: [tenantId, 'social', 'following'] }),
      ]);
    },
    onError: (error) => toast.error(socialFailureMessage(t, error, 'follow')),
  });

  if (followers.error && classifyError(followers.error) === 'unavailable')
    return (
      <Tooltip>
        <TooltipTrigger asChild>
          <span className="inline-flex cursor-not-allowed" data-testid={`${type}-follow-unavailable`}>
            <Button variant="outline" disabled aria-disabled tabIndex={-1} data-testid={`${type}-follow`}>
              <BellOffIcon />
              {t('social.follow.follow')}
            </Button>
          </span>
        </TooltipTrigger>
        <TooltipContent>{t('social.follow.unavailable')}</TooltipContent>
      </Tooltip>
    );

  return (
    <Can permission={READ_PERMISSION[type]} resource={{ type, id }} mode="disable">
      <Button
        variant={following ? 'secondary' : 'outline'}
        onClick={() => toggle.mutate()}
        disabled={followers.isPending || me.isPending || toggle.isPending || Boolean(followers.error)}
        aria-pressed={following}
        data-testid={`${type}-follow`}
        data-following={following ? 'true' : 'false'}
      >
        {toggle.isPending ? <Spinner /> : following ? <BellRingIcon /> : <BellIcon />}
        {following ? t('social.follow.following') : t('social.follow.follow')}
        {followers.isSuccess && (
          <span
            className="ml-0.5 font-mono text-2xs text-muted-foreground tabular-nums"
            aria-label={t('social.follow.followers', { count })}
            data-testid={`${type}-followers-count`}
          >
            {count}
          </span>
        )}
      </Button>
    </Can>
  );
}
