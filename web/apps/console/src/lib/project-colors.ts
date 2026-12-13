// SPDX-License-Identifier: Apache-2.0
/**
 * Couleur d'un projet (champ `badge` du schéma `Project`), retour de Vincent du 2026-11-06 : une
 * palette de pastilles au lieu d'une liste déroulante de six tons.
 *
 * La valeur STOCKÉE reste un nom de ton, jamais une couleur : les six valeurs déjà écrites
 * (`primary`, `info`, `success`, `warning`, `danger`, `neutral`) gardent leur rendu, quatre
 * s'ajoutent. Une valeur inconnue (repère `#1a2b3c` de l'ancienne console) se rend en neutre et
 * n'est réécrite que si l'on choisit une autre couleur.
 *
 * Chaque pastille est un TOKEN existant (`@graalsystems/tokens`), aucune valeur écrite. Exclus :
 *   - `agent` (fuchsia), réservé aux agents IA ;
 *   - `chart-4` (orange de dataviz), sous 3:1 sur le bloc Projet en clair (2,75:1) ;
 *   - `chart-2`, un second bleu trop proche d'`info` (et 3,12:1 seulement en clair) ;
 *   - les `*-text` et `*-subtle`, qui doublent les teintes ci-dessous.
 * Contraste MESURÉ par `e2e/projet-vue-ensemble.spec.ts` : chaque pastille ≥ 3:1 (WCAG 1.4.11) sur le
 * fond du bloc Projet de la barre latérale, en clair et en sombre (au calcul, sur les tokens : 3,18:1
 * au plus juste, `scheduled` en clair ; 3,61:1 pour `signal` en sombre).
 *
 * Les libellés nomment une TEINTE (« Vert »), pas un statut : la couleur d'un projet ne dit rien de
 * son état.
 */
export const PROJECT_COLORS = [
  { value: 'primary', tone: 'bg-signal', labelKey: 'projectColor.colors.primary' },
  { value: 'info', tone: 'bg-info', labelKey: 'projectColor.colors.info' },
  { value: 'teal', tone: 'bg-chart-5', labelKey: 'projectColor.colors.teal' },
  { value: 'success', tone: 'bg-success', labelKey: 'projectColor.colors.success' },
  { value: 'lime', tone: 'bg-chart-1', labelKey: 'projectColor.colors.lime' },
  { value: 'amber', tone: 'bg-scheduled', labelKey: 'projectColor.colors.amber' },
  { value: 'warning', tone: 'bg-warning', labelKey: 'projectColor.colors.warning' },
  { value: 'danger', tone: 'bg-danger', labelKey: 'projectColor.colors.danger' },
  { value: 'pink', tone: 'bg-chart-3', labelKey: 'projectColor.colors.pink' },
  { value: 'neutral', tone: 'bg-muted-foreground', labelKey: 'projectColor.colors.neutral' },
] as const;

export type ProjectColor = (typeof PROJECT_COLORS)[number]['value'];

/** Couleur d'un projet qui n'en a pas (ou dont la valeur n'est pas dans la palette). */
export const DEFAULT_PROJECT_COLOR: ProjectColor = 'neutral';

export const isProjectColor = (value: unknown): value is ProjectColor =>
  PROJECT_COLORS.some((color) => color.value === value);

/** Classe d'aplat (`bg-*`) de la pastille d'un projet ; neutre pour une valeur hors palette. */
export const projectColorTone = (badge: string | null | undefined): string =>
  PROJECT_COLORS.find((color) => color.value === badge)?.tone ?? 'bg-muted-foreground';
