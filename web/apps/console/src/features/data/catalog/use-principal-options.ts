// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { groupsQuery, membersQuery } from '@/features/access/access-api';
import type { PrincipalOption } from './catalog-governance';

/** Noms des membres et des groupes, pour afficher un principal autrement que par son identifiant. */
export function usePrincipalOptions(tenantId: string, enabled = true): PrincipalOption[] {
  const { t } = useTranslation();
  const members = useQuery({ ...membersQuery(tenantId), enabled });
  const groups = useQuery({ ...groupsQuery(tenantId), enabled });
  return [
    ...(members.data ?? [])
      .filter((member) => member.id)
      .map((member) => ({
        key: `user:${member.id}`,
        label:
          [member.firstname, member.lastname].filter(Boolean).join(' ') ||
          member.username ||
          (member.id as string),
      })),
    ...(groups.data ?? [])
      .filter((group) => group.id)
      .map((group) => ({
        key: `group:${group.id}`,
        label: t('catalogTable.governance.groupLabel', { name: group.name ?? (group.id as string) }),
      })),
  ];
}
