// SPDX-License-Identifier: Apache-2.0
/** English counterpart of `project-overview.fr.ts` (same keys, same interpolations). */
export const projectContentsEn = {
  title: 'Project contents',
  count_one: '{{count}} item',
  count_other: '{{count}} items',
  countPartial_one: '{{count}}+',
  countPartial_other: '{{count}}+',
  viewAll: 'View all',
  viewAllOf: 'View all: {{what}}',
  more_one: 'and {{count}} more',
  more_other: 'and {{count}} more',
  updated: 'updated {{when}}',
  sections: {
    jobs: {
      title: 'Jobs',
      empty: 'No jobs',
      emptyHelp: 'Create a job from the project’s Jobs page.',
      noRecentRun: 'no recent run',
    },
    workflows: {
      title: 'Workflows',
      empty: 'No workflows',
      emptyHelp: 'A workflow chains jobs on a schedule.',
    },
    triggers: {
      title: 'Triggers',
      empty: 'No triggers',
      emptyHelp: 'A trigger starts a job or a workflow on an event.',
    },
    connections: {
      title: 'Data connections',
      empty: 'No connections',
      emptyHelp: 'A connection describes a database, a store or an API that jobs read.',
      managed: 'managed by graal',
    },
    warehouses: {
      title: 'Warehouses and databases',
      empty: 'No attached warehouse',
      emptyHelp:
        'A warehouse is attached by the graal.systems/project label or by a connection of the project.',
    },
    streams: {
      title: 'Streams',
      empty: 'No attached stream',
      emptyHelp: 'A stream is attached by the graal.systems/project label or by a connection of the project.',
    },
    workspaces: {
      title: 'Workspaces',
      empty: 'No workspaces',
      emptyHelp: 'A workspace is attached to the project when created or in its definition.',
    },
    endpoints: {
      title: 'Endpoints',
      empty: 'No endpoints',
      emptyHelp: 'An endpoint serves a version of a registry model online.',
    },
  },
} as const;

export const projectColorEn = {
  title: 'Project color',
  description:
    'The project’s dot in the sidebar, the project switcher and the project list. It says nothing about the project’s state.',
  palette: 'Color',
  legacy:
    'Marker inherited from the former console ({{value}}): it shows as gray and stays as is until a color is chosen.',
  preview: 'Sidebar preview',
  modes: { dark: 'Dark', light: 'Light' },
  darkPreviewUnavailable: 'The dark preview shows when the console is in dark mode.',
  save: 'Save color',
  saved: 'Project color saved.',
  failed: 'The project color was not saved.',
  colors: {
    primary: 'Indigo',
    info: 'Blue',
    teal: 'Teal',
    success: 'Green',
    lime: 'Lime',
    amber: 'Amber',
    warning: 'Orange',
    danger: 'Red',
    pink: 'Pink',
    neutral: 'Gray',
  },
} as const;

export const secretUsageEn = {
  columns: { project: 'Project', destination: 'Destination', usedBy: 'Used by' },
  noProject: 'No project',
  none: 'No job or connection',
  unknown: 'Not readable',
  partial: '(partial read)',
  more_one: '+{{count}}',
  more_other: '+{{count}}',
  kinds: { job: 'Job', connection: 'Connection' },
} as const;
