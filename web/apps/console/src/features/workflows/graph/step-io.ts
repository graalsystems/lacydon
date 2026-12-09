// SPDX-License-Identifier: Apache-2.0
import { bindingsOf, type BindingRole } from '@/features/jobs/connection-bindings';
import { stepTarget } from './step-links';
import type { EditorStep } from './workflow-graph';

/**
 * Les ENTRÉES et SORTIES d'une étape, portées par sa carte (retour de Vincent du 2026-11-08 : « mettre les
 * inputs et outputs directement sur la carte du job »). Le graphe ne dessine plus que le flux de CONTRÔLE ;
 * le flux de DONNÉES se lit sur les cartes (pastilles), par la mise en évidence d'une connexion (survol d'une
 * pastille, ligne du panneau « Données ») et dans ce panneau.
 *
 * Source des liaisons (ADR 0109) : `options.connection_bindings` du job qu'une étape `job` lance (la liste des
 * jobs du projet, une requête) ; une étape `script` qui porte elle-même des `connection_bindings` (champ inconnu
 * gardé par l'éditeur) les montre aussi. Déduites, jamais écrites dans la définition.
 */
export type IoPill = {
  connectionId: string;
  role: BindingRole;
  /** Préfixes des variables du run, sans doublon (un job peut lier deux fois la même connexion). */
  prefixes: string[];
  /** Nom de la connexion, s'il est connu de la liste du projet ; sinon on affiche l'identifiant court. */
  name?: string;
  /** Type de la connexion (icône, infobulle). */
  type?: string;
};

export type StepIo = { sources: IoPill[]; destinations: IoPill[] };

/** Une connexion du workflow, pour le panneau « Données » : qui la lit, qui l'écrit (identifiants d'étapes). */
export type DataConnection = {
  connectionId: string;
  name?: string;
  type?: string;
  readers: string[];
  writers: string[];
};

export type WorkflowIo = {
  byStep: Map<string, StepIo>;
  connections: DataConnection[];
  /** Préfixe commun aux noms des connexions (« c360- »), retiré des pastilles. */
  commonPrefix: string;
};

/** Au plus deux pastilles par rangée ; au-delà, « +N ». */
export const IO_PILLS_PER_ROW = 2;

type JobLike = { id?: string; options?: unknown };
type ConnectionLike = { id?: string; name?: string; type?: string };

export const EMPTY_IO: WorkflowIo = { byStep: new Map(), connections: [], commonPrefix: '' };

/** Les liaisons de chaque étape et l'inventaire des connexions du workflow, dans l'ordre des étapes. */
export function workflowIo(
  steps: readonly EditorStep[],
  jobs: readonly JobLike[] | undefined,
  connections?: readonly ConnectionLike[],
): WorkflowIo {
  const byJob = new Map((jobs ?? []).flatMap((job) => (job.id ? [[job.id, job] as const] : [])));
  const byId = new Map((connections ?? []).flatMap((item) => (item.id ? [[item.id, item] as const] : [])));
  const byStep = new Map<string, StepIo>();
  const inventory = new Map<string, DataConnection>();
  for (const step of steps) {
    const target = stepTarget(step.task);
    const options =
      target?.kind === 'job'
        ? byJob.get(target.id)?.options
        : step.task.type === 'script'
          ? step.task
          : undefined;
    const bindings = bindingsOf(options).filter((binding) => binding.connection_id);
    if (bindings.length === 0) continue;
    const io: StepIo = { sources: [], destinations: [] };
    for (const binding of bindings) {
      const known = byId.get(binding.connection_id);
      const row = binding.role === 'source' ? io.sources : io.destinations;
      let pill = row.find((item) => item.connectionId === binding.connection_id);
      if (!pill) {
        pill = {
          connectionId: binding.connection_id,
          role: binding.role,
          prefixes: [],
          ...(known?.name ? { name: known.name } : {}),
          ...(known?.type ? { type: known.type } : {}),
        };
        row.push(pill);
      }
      if (binding.prefix && !pill.prefixes.includes(binding.prefix)) pill.prefixes.push(binding.prefix);
      let entry = inventory.get(binding.connection_id);
      if (!entry) {
        entry = {
          connectionId: binding.connection_id,
          ...(known?.name ? { name: known.name } : {}),
          ...(known?.type ? { type: known.type } : {}),
          readers: [],
          writers: [],
        };
        inventory.set(binding.connection_id, entry);
      }
      const list = binding.role === 'source' ? entry.readers : entry.writers;
      if (!list.includes(step.id)) list.push(step.id);
    }
    byStep.set(step.id, io);
  }
  const list = [...inventory.values()];
  return {
    byStep,
    connections: list,
    commonPrefix: commonNamePrefix(list.flatMap((item) => (item.name ? [item.name] : []))),
  };
}

/** Nombre de rangées (sources, destinations) qu'une carte porte : 0, 1 ou 2. */
export const ioRowsOf = (io: StepIo | undefined): number =>
  io ? (io.sources.length > 0 ? 1 : 0) + (io.destinations.length > 0 ? 1 : 0) : 0;

/** Les pastilles affichées d'une rangée, et le nombre de celles qui passent dans « +N ». */
export function visiblePills<T>(pills: readonly T[], max = IO_PILLS_PER_ROW): { shown: T[]; more: T[] } {
  // Au-delà de `max`, les suivantes passent dans « +N » (infobulle : leurs noms).
  if (pills.length <= max) return { shown: [...pills], more: [] };
  return { shown: pills.slice(0, max), more: pills.slice(max) };
}

/** Caractères d'un libellé quand deux pastilles partagent une rangée (mesuré : ~10 tiennent dans une carte). */
export const IO_PAIR_LABEL_MAX = 10;

/**
 * Le libellé d'une pastille qui partage sa rangée, coupé AU MILIEU : la fin du nom est ce qui distingue deux
 * connexions voisines (`pennylanemock-lyon`, `pennylanemock-paris` → `penny…lyon`, `penn…paris`) — une coupe en
 * fin les rendait identiques (`pennylane…`). Le dernier segment est gardé entier s'il laisse 3 caractères de tête.
 */
export function pairLabel(label: string, max = IO_PAIR_LABEL_MAX): string {
  if (label.length <= max) return label;
  const last = label.split(/[-_.]/u).at(-1) ?? '';
  const tail = last && last.length <= max - 4 ? last : label.slice(-Math.floor((max - 1) / 2));
  return `${label.slice(0, max - 1 - tail.length)}…${tail}`;
}

/**
 * Les libellés d'une rangée : intacts s'ils tiennent ENSEMBLE (≈ 2 × `IO_PAIR_LABEL_MAX` caractères), sinon chacun
 * coupé au milieu dans la place que lui laisse son voisin (au moins `IO_PAIR_LABEL_MAX`).
 */
export function rowLabels(labels: readonly string[], max = IO_PAIR_LABEL_MAX): string[] {
  const total = labels.reduce((sum, label) => sum + label.length, 0);
  if (labels.length < 2 || total <= 2 * max) return [...labels];
  return labels.map((label) => pairLabel(label, Math.max(max, 2 * max - (total - label.length))));
}

/** Une étape lit ou écrit-elle cette connexion ? */
export const stepUses = (io: StepIo | undefined, connectionId: string): boolean =>
  Boolean(
    io &&
    (io.sources.some((pill) => pill.connectionId === connectionId) ||
      io.destinations.some((pill) => pill.connectionId === connectionId)),
  );

/**
 * Le préfixe commun aux noms (à une frontière de « - » ou « _ »), s'il en reste quelque chose de chaque nom :
 * `c360-ui-boondmanager-com`, `c360-base-dlt` → `c360-`. Un seul nom : aucun préfixe (rien à comparer).
 */
export function commonNamePrefix(names: readonly string[]): string {
  if (names.length < 2) return '';
  let prefix = names[0]!;
  for (const name of names.slice(1)) {
    let index = 0;
    while (index < prefix.length && index < name.length && prefix[index] === name[index]) index += 1;
    prefix = prefix.slice(0, index);
  }
  const cut = Math.max(prefix.lastIndexOf('-'), prefix.lastIndexOf('_'));
  if (cut < 0) return '';
  const result = prefix.slice(0, cut + 1);
  return names.every((name) => name.length > result.length) ? result : '';
}

/** Suffixes de domaine reconnus dans un nom dérivé d'un hôte (`api-webflow-com`). */
const TLDS = new Set([
  'com',
  'fr',
  'net',
  'org',
  'io',
  'eu',
  'de',
  'uk',
  'co',
  'ai',
  'app',
  'dev',
  'cloud',
  'systems',
  'internal',
  'local',
]);

/**
 * Le nom COURT d'une connexion sur une pastille : sans le préfixe commun du workflow, et un nom tiré d'un
 * hôte réduit à son nom de domaine (`c360-ui-boondmanager-com` → `boondmanager`,
 * `c360-app-pennylane-com-france` → `pennylane-france`, `c360-login-microsoftonline-com` → `microsoftonline`).
 * Le nom entier reste dans l'infobulle et le panneau « Données ».
 */
export function shortConnectionName(name: string, commonPrefix = ''): string {
  const rest = commonPrefix && name.startsWith(commonPrefix) ? name.slice(commonPrefix.length) : name;
  const parts = rest.split(/[-_.]/u).filter(Boolean);
  // Le DERNIER suffixe de domaine qui n'est pas le premier mot : ce qui précède est l'hôte, ce qui suit un
  // qualificatif (`-france`, le compte).
  let tld = -1;
  for (let index = parts.length - 1; index > 0; index -= 1)
    if (TLDS.has(parts[index]!.toLowerCase())) {
      tld = index;
      break;
    }
  if (tld < 1) return rest || name;
  return [parts[tld - 1]!, ...parts.slice(tld + 1)].join('-');
}

/** Le libellé d'une pastille : le nom court, sinon l'identifiant (court s'il est opaque). */
export const pillLabel = (
  pill: { name?: string; connectionId: string },
  commonPrefix: string,
  short: (id: string) => string,
) => (pill.name ? shortConnectionName(pill.name, commonPrefix) : short(pill.connectionId));
