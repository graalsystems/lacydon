// SPDX-License-Identifier: Apache-2.0
import { useTranslation } from 'react-i18next';
import type { ContractAssignmentRow, ContractRoleAssignment } from '@/api/contract';
import type { ListColumn } from '@/components/patterns';
import { Badge } from '@/components/ui/badge';

/**
 * End date of an assignment (ADR 0134). The API says `expired` with the database clock; the date is
 * also compared here, for a list that stayed open past it.
 */
export function isExpired(assignment: ContractRoleAssignment | undefined, now = Date.now()): boolean {
  if (assignment?.expired) return true;
  return Boolean(assignment?.expires_at) && Date.parse(assignment?.expires_at ?? '') <= now;
}

/** The rows that grant something: counts of holders and of roles leave the expired ones out. */
export const activeRows = (rows: ContractAssignmentRow[] | undefined) =>
  (rows ?? []).filter((row) => !isExpired(row.assignment));

/** Greys the whole row; the word in the "Until" column says why, colour is not the only sign. */
export const expiredRowClass = (row: ContractAssignmentRow) =>
  isExpired(row.assignment) ? 'bg-surface-2 [&_td]:text-muted-foreground [&_td_*]:text-muted-foreground' : '';

export function useUntilColumn(): ListColumn<ContractAssignmentRow> {
  const { t, i18n } = useTranslation();
  const format = new Intl.DateTimeFormat(i18n.language, { dateStyle: 'medium', timeStyle: 'short' });
  return {
    id: 'until',
    header: t('security.assignments.columns.until'),
    align: 'end',
    className: 'whitespace-nowrap',
    headClassName: 'whitespace-nowrap',
    // No end date sorts after every date.
    sortValue: (row) => row.assignment?.expires_at ?? '9999',
    cell: (row) => {
      const end = row.assignment?.expires_at;
      if (!end) return <span className="text-muted-foreground">{t('security.assignments.noEnd')}</span>;
      return (
        <span className="inline-flex items-center justify-end gap-2" data-testid="assignment-until">
          {isExpired(row.assignment) && <Badge variant="outline">{t('security.assignments.expired')}</Badge>}
          <time dateTime={end} className="text-muted-foreground">
            {format.format(new Date(end))}
          </time>
        </span>
      );
    },
  };
}
