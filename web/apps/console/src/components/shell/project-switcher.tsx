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
import type { ProjectChoice } from './types';

/**
 * Sélecteur de projet, dans le fil d'Ariane juste après l'organisation (le bloc « Projet » de la barre
 * latérale porte le même, `app-sidebar.tsx`, testid `sidebar-project-switcher`). Le projet courant vit dans
 * l'URL (`/$tenant/projects/$projectId/…`) : choisir un autre projet, c'est changer d'URL — la
 * coquille décide de la cible (même section dans l'autre projet).
 */
export function ProjectSwitcher({
  projects,
  current,
  onSelect,
  onShowAll,
}: {
  projects: ProjectChoice[];
  current: ProjectChoice;
  onSelect: (project: ProjectChoice) => void;
  onShowAll: () => void;
}) {
  const { t } = useTranslation();
  return (
    <DropdownMenu>
      <DropdownMenuTrigger asChild>
        <Button
          variant="ghost"
          size="sm"
          className="gap-1.5 px-1.5 text-foreground"
          aria-label={t('topbar.switchProject')}
          data-testid="project-switcher"
        >
          {/* Pastille d'accent : le projet ouvert se repère dans le fil d'Ariane comme dans la barre latérale
              (bloc teinté `signal`, règle 22). `signal` sur le fond : 3:1 au moins dans les deux modes. */}
          <span
            aria-hidden
            className="size-2 shrink-0 rounded-full bg-signal ring-2 ring-signal/25"
            data-testid="project-switcher-dot"
          />
          <span className="font-semibold">{current.name}</span>
          <ChevronsUpDownIcon className="size-3.5 text-muted-foreground" />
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
