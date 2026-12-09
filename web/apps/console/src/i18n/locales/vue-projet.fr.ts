// SPDX-License-Identifier: Apache-2.0
/**
 * Retours de Vincent du 2026-11-06 : contenu de la vue d'ensemble d'un projet
 * (`features/overview/project-contents-view.tsx`), couleur du projet (`features/projects/project-color.tsx`)
 * et rattachement des secrets (`features/access/secrets/secret-usage*.ts(x)`).
 */
export const projectContentsFr = {
  title: 'Contenu du projet',
  count_one: '{{count}} élément',
  count_other: '{{count}} éléments',
  countPartial_one: '{{count}}+',
  countPartial_other: '{{count}}+',
  viewAll: 'Voir tout',
  viewAllOf: 'Voir tout : {{what}}',
  more_one: 'et {{count}} autre',
  more_other: 'et {{count}} autres',
  updated: 'modifié {{when}}',
  sections: {
    jobs: {
      title: 'Jobs',
      empty: 'Aucun job',
      emptyHelp: 'Créez un job depuis la page Jobs du projet.',
      noRecentRun: 'aucun run récent',
    },
    workflows: {
      title: 'Workflows',
      empty: 'Aucun workflow',
      emptyHelp: 'Un workflow enchaîne des jobs selon une planification.',
    },
    triggers: {
      title: 'Déclencheurs',
      empty: 'Aucun déclencheur',
      emptyHelp: 'Un déclencheur lance un job ou un workflow sur un événement.',
    },
    connections: {
      title: 'Connexions de données',
      empty: 'Aucune connexion',
      emptyHelp: 'Une connexion décrit une base, un dépôt ou une API que lisent les jobs.',
      managed: 'gérée par graal',
    },
    warehouses: {
      title: 'Entrepôts et bases',
      empty: 'Aucun entrepôt rattaché',
      emptyHelp:
        'Un entrepôt s’y rattache par le label graal.systems/project ou par une connexion du projet.',
    },
    streams: {
      title: 'Flux',
      empty: 'Aucun flux rattaché',
      emptyHelp: 'Un flux s’y rattache par le label graal.systems/project ou par une connexion du projet.',
    },
    workspaces: {
      title: 'Espaces de travail',
      empty: 'Aucun espace de travail',
      emptyHelp: 'Un espace de travail se rattache au projet à sa création ou dans sa définition.',
    },
    endpoints: {
      title: 'Endpoints',
      empty: 'Aucun endpoint',
      emptyHelp: 'Un endpoint sert en ligne une version d’un modèle du registre.',
    },
  },
} as const;

export const projectColorFr = {
  title: 'Couleur du projet',
  description:
    'La pastille du projet dans la barre latérale, le sélecteur de projet et la liste des projets. Elle ne dit rien de l’état du projet.',
  palette: 'Couleur',
  legacy:
    'Repère hérité de l’ancienne console ({{value}}) : il s’affiche en gris et reste tel quel tant qu’aucune couleur n’est choisie.',
  preview: 'Aperçu dans la barre latérale',
  modes: { dark: 'Sombre', light: 'Clair' },
  darkPreviewUnavailable: 'L’aperçu sombre s’affiche quand la console est en mode sombre.',
  save: 'Enregistrer la couleur',
  saved: 'Couleur du projet enregistrée.',
  failed: 'La couleur du projet n’a pas été enregistrée.',
  colors: {
    primary: 'Indigo',
    info: 'Bleu',
    teal: 'Sarcelle',
    success: 'Vert',
    lime: 'Anis',
    amber: 'Ambre',
    warning: 'Orange',
    danger: 'Rouge',
    pink: 'Rose',
    neutral: 'Gris',
  },
} as const;

export const secretUsageFr = {
  columns: { project: 'Projet', destination: 'Destination', usedBy: 'Utilisé par' },
  noProject: 'Sans projet',
  none: 'Aucun job ni connexion',
  unknown: 'Non lisible',
  partial: '(lecture partielle)',
  more_one: '+{{count}}',
  more_other: '+{{count}}',
  kinds: { job: 'Job', connection: 'Connexion' },
} as const;
