// SPDX-License-Identifier: Apache-2.0
import { CheckIcon, ChevronsUpDownIcon, FolderKanbanIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { Button } from '@/components/ui/button';
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu';
import { cn } from '@/lib/utils';
import type { ProjectChoice } from './types';

/**
 * Project selector, in the breadcrumb right after the organization (the sidebar "Project" block
 * carries the same one, `app-sidebar.tsx`, testid `sidebar-project-switcher`). The current project lives in
 * the URL (`/$tenant/projects/$projectId/…`): choosing another project means changing URL — the
 * shell decides the target (same section in the other project).
 */
export function ProjectSwitcher({
  projects,
  current,
  onSelect,
  onShowAll,
  compact,
}: {
  projects: ProjectChoice[];
  current: ProjectChoice;
  onSelect: (project: ProjectChoice) => void;
  onShowAll: () => void;
  /** More steps follow in the path: in a tight bar, the chip stands for the project's name. */
  compact?: boolean;
}) {
  const { t } = useTranslation();
  return (
    <DropdownMenu>
      <DropdownMenuTrigger asChild>
        <Button
          variant="ghost"
          size="sm"
          className={cn(
            'min-w-6 gap-1.5 px-1.5 text-foreground',
            !compact &&
              'group-data-[fold=3]/path:max-w-full group-data-[fold=3]/path:min-w-0 group-data-[fold=3]/path:shrink',
          )}
          aria-label={t('topbar.switchProject')}
          data-testid="project-switcher"
        >
          {/* Accent chip: the open project is spotted in the breadcrumb as in the sidebar
              (block tinted `signal`, rule 22). `signal` on the background: at least 3:1 in both modes. */}
          <span
            aria-hidden
            className="size-2 shrink-0 rounded-full bg-signal ring-2 ring-signal/25"
            data-testid="project-switcher-dot"
          />
          <span
            className={cn(
              'font-semibold',
              compact ? 'group-data-[fold=3]/path:hidden' : 'group-data-[fold=3]/path:truncate',
            )}
            data-slot="crumb-name"
          >
            {current.name}
          </span>
          <ChevronsUpDownIcon
            className={cn('size-3.5 text-muted-foreground', compact && 'group-data-squeeze/path:hidden')}
          />
        </Button>
      </DropdownMenuTrigger>
      <DropdownMenuContent align="start" className="w-64">
        <DropdownMenuLabel>{t('topbar.project')}</DropdownMenuLabel>
        {projects.map((project) => (
          <DropdownMenuItem key={project.id} onSelect={() => onSelect(project)}>
            <span className="flex-1 truncate">{project.name}</span>
            {project.id === current.id && <CheckIcon className="text-signal-text" />}
          </DropdownMenuItem>
        ))}
        <DropdownMenuSeparator />
        <DropdownMenuItem onSelect={onShowAll}>
          <FolderKanbanIcon />
          {t('topbar.allProjects')}
        </DropdownMenuItem>
      </DropdownMenuContent>
    </DropdownMenu>
  );
}
