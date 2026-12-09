// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { Link, useNavigate } from '@tanstack/react-router';
import { UserPlusIcon, UsersIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { projectQuery } from '@/api/queries';
import { PageHeader } from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { accessHref } from '../access-api';
import { ResourceAccess } from '../assignment-lists';
import { GrantForm } from '../grant-form';

/**
 * Membres d'un projet (porting README #30, « Projet — permissions ») : qui porte un rôle SUR ce
 * projet — utilisateurs, groupes, jetons d'agent. `GET /assignments?resource_type=project&resource_id=`,
 * révocation par ligne (`RevokeButton`, `/project/grant`). Ajouter un membre, c'est lui accorder un
 * rôle sur le projet (`POST /assignments`) : le contrat n'a pas d'autre notion d'appartenance.
 */
export function ProjectMembersPage({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t } = useTranslation();
  const project = useQuery(projectQuery(tenantId, projectId));
  return (
    <ResourceAccess
      tenantId={tenantId}
      resource={{ type: 'project', id: projectId }}
      title={t('access.projectMembers.title')}
      description={
        project.data?.name
          ? t('access.projectMembers.subtitle', { project: project.data.name })
          : t('access.projectMembers.subtitle', { context: 'unnamed' })
      }
      searchPlaceholder={t('access.projectMembers.searchPlaceholder')}
      primaryAction={{
        label: t('access.projectMembers.add'),
        icon: UserPlusIcon,
        to: `${accessHref.projectMembers(tenantId, projectId)}/new`,
        permission: '/project/grant',
        resource: { type: 'project', id: projectId },
      }}
      secondaryActions={
        <Button asChild variant="outline" size="sm">
          <Link to={accessHref.members(tenantId)} data-testid="project-members-tenant-link">
            <UsersIcon />
            {t('access.projectMembers.tenantMembers')}
          </Link>
        </Button>
      }
      empty={{
        title: t('access.projectMembers.empty.title'),
        description: t('access.projectMembers.empty.description'),
      }}
      testId="project-members"
    />
  );
}

export function ProjectMemberAddPage({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const project = useQuery(projectQuery(tenantId, projectId));
  const back = () => void navigate({ to: accessHref.projectMembers(tenantId, projectId) });
  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader
        title={t('access.projectMembers.addTitle')}
        description={
          project.data?.name
            ? t('access.projectMembers.addSubtitle', { project: project.data.name })
            : t('access.projectMembers.addSubtitle', { context: 'unnamed' })
        }
      />
      <GrantForm
        tenantId={tenantId}
        resource={{ type: 'project', id: projectId }}
        onDone={back}
        onCancel={back}
        testId="project-member-form"
      />
    </div>
  );
}
