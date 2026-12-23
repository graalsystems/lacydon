// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { CheckIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { patchProject, type ContractProject } from '@/api/contract';
import { queryKeys } from '@/api/queries';
import { Can, classifyError, problemDescription } from '@/components/patterns';
import { ProjectBlockPreview } from '@/components/shell/app-sidebar';
import { Button } from '@/components/ui/button';
import { ToggleGroup, ToggleGroupItem } from '@/components/ui/toggle-group';
import { isProjectColor, PROJECT_COLORS } from '@/lib/project-colors';
import { cn } from '@/lib/utils';
import { useTheme } from '@/theme/theme-provider';

/**
 * Project color (feedback from Vincent of 2026-11-06: "the current handling, not great") — a palette
 * of swatches (`lib/project-colors.ts`, tokens only) and the LIVE preview of the "Project" block of the
 * sidebar (rule 22), in dark and light.
 *
 * Storage unchanged: the project's `badge` field, a tone name. A value outside the palette (`#hex` marker
 * of the old console) is flagged and left as is until something has been chosen. Saving
 * emits the JSON Patch of that single field (`toJsonPatch`: `replace /badge`, or `add` if it was missing);
 * without a change, no request.
 *
 * The DARK preview exists only if the console is in dark mode: this was true of the old tokens, whose
 * dark values were the `:root` defaults with no selector of their own (a `data-mode="dark"` subtree
 * in a light page stayed light). `@graalsystems/tokens` now redeclares them under `[data-mode="dark"]`:
 * the dark preview would be possible everywhere, but the page keeps its behavior (gapless migration).
 * The light preview, for its part, can be placed anywhere.
 */
export function ProjectColorSection({ tenantId, project }: { tenantId: string; project: ContractProject }) {
  const { t } = useTranslation();
  const { mode } = useTheme();
  const queryClient = useQueryClient();
  const stored = project.badge;
  const [chosen, setChosen] = useState<string | undefined>(isProjectColor(stored) ? stored : undefined);
  const name = project.name ?? project.id ?? '';
  const shown = chosen ?? stored;
  const changed = chosen !== undefined && chosen !== stored;
  const resource = { type: 'project', id: project.id ?? '' };

  const save = useMutation({
    mutationFn: (badge: string) =>
      patchProject(project.id ?? '', toJsonPatch(project, { ...project, badge })),
    onSuccess: async (saved) => {
      toast.success(t('projectColor.saved'));
      queryClient.setQueryData(queryKeys.project(tenantId, project.id ?? ''), saved);
      // The sidebar reads the project list: it picks up the new color.
      await queryClient.invalidateQueries({ queryKey: queryKeys.projects(tenantId) });
    },
    // A 501 is not an outage: neutral tone (console rule 2), the rest as errors.
    onError: (error) => {
      const kind = classifyError(error);
      const description = problemDescription(t, kind, error);
      if (kind === 'unavailable') toast.info(t('projectColor.failed'), { description });
      else toast.error(t('projectColor.failed'), { description });
    },
  });

  const legacy = stored && !isProjectColor(stored) ? stored : undefined;

  return (
    <section
      aria-labelledby="project-color-title"
      className="space-y-4 rounded-xl border bg-surface-1 px-4 py-4"
      data-testid="project-color"
    >
      <div className="space-y-1">
        <h2 id="project-color-title" className="text-body font-semibold text-foreground">
          {t('projectColor.title')}
        </h2>
        <p className="text-control text-muted-foreground">{t('projectColor.description')}</p>
      </div>

      <ToggleGroup
        type="single"
        value={chosen ?? ''}
        onValueChange={(value) => {
          if (value) setChosen(value);
        }}
        aria-label={t('projectColor.palette')}
        className="flex-wrap"
        spacing={1}
        data-testid="project-color-palette"
      >
        {PROJECT_COLORS.map((color) => {
          const label = t(color.labelKey);
          const selected = chosen === color.value;
          return (
            <ToggleGroupItem
              key={color.value}
              value={color.value}
              aria-label={label}
              title={label}
              className="size-9 rounded-full p-0 data-[state=on]:bg-surface-3"
              data-testid={`project-color-${color.value}`}
            >
              <span
                aria-hidden
                className={cn(
                  'inline-flex size-6 items-center justify-center rounded-full',
                  color.tone,
                  selected && 'ring-2 ring-foreground ring-offset-2 ring-offset-surface-1',
                )}
              >
                {selected && <CheckIcon className="size-3.5 text-background" />}
              </span>
            </ToggleGroupItem>
          );
        })}
      </ToggleGroup>

      {legacy && (
        <p className="text-control text-muted-foreground" data-testid="project-color-legacy">
          {t('projectColor.legacy', { value: legacy })}
        </p>
      )}

      <div className="space-y-2">
        <h3 className="text-caption text-muted-foreground uppercase">{t('projectColor.preview')}</h3>
        <div className="flex flex-wrap gap-4" data-testid="project-color-previews">
          <figure className="space-y-1.5">
            {mode === 'dark' ? (
              <ProjectBlockPreview
                name={name}
                badge={shown}
                mode="dark"
                testId="project-color-preview-dark"
              />
            ) : (
              <p
                className="flex h-[120px] w-60 items-center rounded-xl border border-dashed px-4 text-control text-muted-foreground"
                data-testid="project-color-preview-dark-unavailable"
              >
                {t('projectColor.darkPreviewUnavailable')}
              </p>
            )}
            <figcaption className="text-xs text-muted-foreground">{t('projectColor.modes.dark')}</figcaption>
          </figure>
          <figure className="space-y-1.5">
            <ProjectBlockPreview
              name={name}
              badge={shown}
              mode="light"
              testId="project-color-preview-light"
            />
            <figcaption className="text-xs text-muted-foreground">{t('projectColor.modes.light')}</figcaption>
          </figure>
        </div>
      </div>

      <div className="flex flex-wrap items-center gap-2">
        <Can permission="/project/edit" resource={resource} mode="disable">
          <Button
            onClick={() => chosen && save.mutate(chosen)}
            disabled={!changed || save.isPending}
            data-testid="project-color-save"
          >
            {t('projectColor.save')}
          </Button>
        </Can>
        {changed && (
          <Button
            variant="ghost"
            onClick={() => setChosen(isProjectColor(stored) ? stored : undefined)}
            data-testid="project-color-reset"
          >
            {t('common.cancel')}
          </Button>
        )}
      </div>
    </section>
  );
}
