// SPDX-License-Identifier: Apache-2.0
import { useEffect, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { AppShell } from '@/components/shell/app-shell';
import type { Crumb } from '@/components/shell/types';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select';
import { LoginPage } from '@/features/auth/login-page';
import { JobsTable } from '@/features/jobs/jobs-table';
import { LANGUAGES, type Language } from '@/i18n';
import { useTheme } from '@/theme/theme-provider';
import { MODES, THEMES, type Mode, type ThemeId } from '@/theme/themes';
import {
  AGENT_EVENTS,
  AGENTS,
  generateLogs,
  JOB_TOTAL,
  JOBS,
  MCP_URL,
  NOTIFICATIONS,
  NOW,
  PROJECT,
  RECENT,
  RUN,
  TENANTS,
  USER,
} from './fixtures';
import { FlowCanvas } from './flow-canvas';
import { RunDetail } from '@/features/runs/run-detail';

export const LAB_VIEWS = ['jobs', 'run', 'palette', 'agents', 'editor', 'login'] as const;
export type LabView = (typeof LAB_VIEWS)[number];

export const isLabView = (value: unknown): value is LabView => LAB_VIEWS.includes(value as LabView);

function LabSelect<T extends string>({
  label,
  value,
  options,
  onChange,
  testId,
}: {
  label: string;
  value: T;
  options: { value: T; label: string }[];
  onChange: (value: T) => void;
  testId: string;
}) {
  return (
    <label className="flex items-center gap-1.5 text-2xs text-subtle-foreground">
      {label}
      <Select value={value} onValueChange={(next) => onChange(next as T)}>
        <SelectTrigger size="sm" className="text-control" data-testid={testId}>
          <SelectValue />
        </SelectTrigger>
        <SelectContent>
          {options.map((option) => (
            <SelectItem key={option.value} value={option.value}>
              {option.label}
            </SelectItem>
          ))}
        </SelectContent>
      </Select>
    </label>
  );
}

export type DesignLabProps = {
  theme: ThemeId;
  mode: Mode;
  view: LabView;
  lang: Language;
  bare: boolean;
  onChange: (next: Partial<{ theme: ThemeId; mode: Mode; view: LabView; lang: Language }>) => void;
};

/**
 * Design lab (dev only): the REAL components of the console, by theme (graal-night) × dark/light.
 * `bare=1` hides the lab toolbar — that is what the Playwright screenshots capture.
 */
export function DesignLab({ theme, mode, view, lang, bare, onChange }: DesignLabProps) {
  const { t, i18n } = useTranslation();
  const { setTheme, setMode } = useTheme();
  const [sidebarOpen, setSidebarOpen] = useState(true);
  const [paletteOpen, setPaletteOpen] = useState(view === 'palette');
  const [agentsOpen, setAgentsOpen] = useState(view === 'agents');
  const [shownView, setShownView] = useState(view);
  const logs = useMemo(() => generateLogs(), []);

  // View change: we realign palette and Agents panel during render
  // (React pattern "adjusting state when a prop changes"), without effect.
  if (shownView !== view) {
    setShownView(view);
    setPaletteOpen(view === 'palette');
    setAgentsOpen(view === 'agents');
  }

  useEffect(() => setTheme(theme), [theme, setTheme]);
  useEffect(() => setMode(mode), [mode, setMode]);
  useEffect(() => {
    if (!i18n.language.startsWith(lang)) void i18n.changeLanguage(lang);
  }, [lang, i18n]);

  const crumbs = useMemo<Crumb[]>(() => {
    // The project is no longer a breadcrumb level: it is the project selector, as in the console.
    const base: Crumb[] = [];
    if (view === 'editor') return [...base, { label: t('nav.items.editor') }];
    if (view === 'run')
      return [
        ...base,
        { label: t('nav.items.jobs') },
        { label: RUN.jobName },
        { label: `#${RUN.number}`, mono: true },
      ];
    return [...base, { label: t('nav.items.jobs') }];
  }, [view, t]);

  const toolbar = bare ? null : (
    <div className="flex shrink-0 flex-wrap items-center gap-3 border-b bg-surface-2 px-3 py-2">
      <span className="text-control font-medium text-foreground">{t('designLab.title')}</span>
      <LabSelect
        testId="lab-theme"
        label={t('designLab.theme')}
        value={theme}
        onChange={(next) => onChange({ theme: next })}
        options={THEMES.map((item) => ({
          value: item.id,
          label: `${item.letter} · ${item.name}${item.recommended ? ` (${t('designLab.recommended')})` : ''}`,
        }))}
      />
      <LabSelect
        testId="lab-mode"
        label={t('designLab.mode')}
        value={mode}
        onChange={(next) => onChange({ mode: next })}
        options={MODES.map((item) => ({ value: item, label: t(`topbar.${item}`) }))}
      />
      <LabSelect
        testId="lab-view"
        label={t('designLab.view')}
        value={view}
        onChange={(next) => onChange({ view: next })}
        options={LAB_VIEWS.map((item) => ({ value: item, label: t(`designLab.views.${item}`) }))}
      />
      <LabSelect
        testId="lab-lang"
        label={t('designLab.language')}
        value={lang}
        onChange={(next) => onChange({ lang: next })}
        options={LANGUAGES.map((item) => ({ value: item, label: item.toUpperCase() }))}
      />
    </div>
  );

  if (view === 'login') {
    return (
      <div className="flex h-svh flex-col overflow-hidden" data-lab-view="login">
        {toolbar}
        <div className="min-h-0 flex-1 overflow-auto">
          <LoginPage />
        </div>
      </div>
    );
  }

  return (
    <div className="flex h-svh flex-col overflow-hidden" data-lab-view={view}>
      {toolbar}
      <div className="min-h-0 flex-1">
        <AppShell
          crumbs={crumbs}
          tenants={TENANTS}
          tenant={TENANTS[0]!}
          // The sidebar's "Project" block and the breadcrumb selector, as in the console.
          project={{
            current: { id: 'prj_conso', name: PROJECT },
            projects: [{ id: 'prj_conso', name: PROJECT }],
            onSelect: () => undefined,
            onShowAll: () => undefined,
          }}
          user={USER}
          notifications={NOTIFICATIONS}
          now={NOW}
          activeItem={view === 'editor' ? 'editor' : 'jobs'}
          navBadges={{ jobs: 4 }}
          sidebarOpen={sidebarOpen}
          onSidebarOpenChange={setSidebarOpen}
          paletteOpen={paletteOpen}
          onPaletteOpenChange={setPaletteOpen}
          agentsOpen={agentsOpen}
          onAgentsOpenChange={setAgentsOpen}
          agents={AGENTS}
          agentEvents={AGENT_EVENTS}
          mcpUrl={MCP_URL}
          recent={RECENT}
          suggestedJob={RUN.jobName}
        >
          {view === 'editor' ? (
            <FlowCanvas />
          ) : view === 'run' ? (
            <RunDetail run={RUN} logs={logs} now={NOW} tenantId={TENANTS[0]!.id} jobId={JOBS[0]!.id} />
          ) : (
            <div className="px-6 py-5">
              <JobsTable jobs={JOBS} total={JOB_TOTAL} project={PROJECT} now={NOW} />
            </div>
          )}
        </AppShell>
      </div>
    </div>
  );
}
