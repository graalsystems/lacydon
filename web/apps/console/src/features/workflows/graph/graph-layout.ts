// SPDX-License-Identifier: Apache-2.0
import { computeLevels, NODE_WIDTH, type EditorStep } from './workflow-graph';

/**
 * Mise en page EN COUCHES du graphe d'un workflow — les ÉTAPES seules, le flux de contrôle (retour de Vincent du
 * 2026-11-08 : les connexions en nœuds mêlaient flux de contrôle et flux de données ; elles sont désormais des
 * pastilles sur les cartes, `step-io.ts`).
 *
 * 1. **Rangs** : une colonne par profondeur (`computeLevels`).
 * 2. **Ordre** dans chaque colonne (Sugiyama) : un lien qui saute des colonnes y passe par des nœuds fictifs, puis
 *    quelques passes alternées (descente, remontée) rangent chaque colonne au BARYCENTRE de ses voisins, suivies
 *    d'échanges de voisins ; on garde l'ordre qui croise le moins (`crossings`).
 * 3. **Hauteurs** : chaque étape vise le centre de ses parents ; la colonne est empilée sans recouvrement, tailles
 *    MESURÉES comprises (pastilles, pied de statut). Une colonne plus longue que `maxRows` se replie en
 *    sous-colonnes DÉCALÉES (en quinconce) : la ligne qui sort d'une carte passe entre les cartes de la sous-colonne
 *    voisine, jamais dessous.
 * 4. **Liens** (`edgeRoutes`) : chaque lien `smoothstep` descend dans l'écart LIBRE le plus proche du milieu
 *    (`stepPosition`), là où ni ses deux traits horizontaux ni son trait vertical ne passent sous une carte.
 *
 * Aucune dépendance (ni dagre, ni elk) : le graphe d'un workflow compte quelques dizaines d'étapes.
 */
export type Size = { width: number; height: number };
export type Box = { x: number; y: number; width: number; height: number };
export type XY = { x: number; y: number };

export type GraphLayout = {
  positions: Map<string, XY>;
  width: number;
  height: number;
  /** Croisements de liens entre colonnes voisines, après réduction (nœuds fictifs compris). */
  crossings: number;
  /** Croisements dans l'ordre de départ (positions enregistrées) : ce que la réduction a gagné. */
  initialCrossings: number;
};

/** En-tête d'une carte (icône, nom, cible), bordures comprises. */
export const STEP_HEADER_HEIGHT = 54;
/** Une rangée de pastilles (`↓` sources, `↑` destinations), hauteur FIXE. */
export const IO_ROW_HEIGHT = 24;
/** Le bloc des rangées : son filet et sa marge. */
export const IO_BLOCK_PADDING = 9;
/** Pied d'une carte (statut, éventail, verrou). */
export const STEP_FOOTER_HEIGHT = 37;

/** Écart entre deux colonnes (rangs), entre deux sous-colonnes d'un rang replié, entre deux cartes. */
const LAYER_GAP = 72;
const SUBCOLUMN_GAP = 40;
const ROW_GAP = 24;
/** Distance minimale entre un trait de lien et une carte qu'il longe. */
const LINE_MARGIN = 10;
const SWEEPS = 8;

/** Taille d'une carte avant mesure : en-tête, rangées de pastilles, pied. */
export const estimatedStepSize = (footer: boolean, ioRows = 0): Size => ({
  width: NODE_WIDTH,
  height:
    STEP_HEADER_HEIGHT +
    (ioRows > 0 ? ioRows * IO_ROW_HEIGHT + IO_BLOCK_PADDING : 0) +
    (footer ? STEP_FOOTER_HEIGHT : 0),
});

type Graph = {
  rank: Map<string, number>;
  parents: Map<string, string[]>;
  ranks: number;
};

function graphOf(steps: readonly EditorStep[]): Graph {
  const idsByName = new Map<string, string[]>();
  for (const step of steps)
    idsByName.set(step.task.name ?? '', [...(idsByName.get(step.task.name ?? '') ?? []), step.id]);
  const rank = new Map<string, number>();
  computeLevels(steps.map((step) => step.task)).forEach((names, level) =>
    names.forEach((name) => (idsByName.get(name) ?? []).forEach((id) => rank.has(id) || rank.set(id, level))),
  );
  const parents = new Map(
    steps.map((step) => [
      step.id,
      (Array.isArray(step.task.depends) ? step.task.depends : [])
        .flatMap((name) => idsByName.get(name) ?? [])
        .filter((id) => id !== step.id),
    ]),
  );
  return { rank, parents, ranks: steps.length === 0 ? 0 : Math.max(0, ...rank.values()) + 1 };
}

/** Un lien entre deux colonnes VOISINES (les liens longs passent par des nœuds fictifs). */
type Hop = { from: string; to: string };

/**
 * L'ordre de chaque colonne qui croise le moins : départ = l'ordre rangé par l'utilisateur (positions
 * enregistrées), puis barycentres alternés et échanges de voisins. Rend aussi les croisements avant et après.
 */
export function orderLayers(steps: readonly EditorStep[]): {
  layers: string[][];
  crossings: number;
  initialCrossings: number;
} {
  const { rank, parents, ranks } = graphOf(steps);
  const index = new Map(steps.map((step, position) => [step.id, position]));
  const stored = (id: string) => steps[index.get(id)!]!.task.position;
  const layers: string[][] = Array.from({ length: ranks }, () => []);
  for (const step of [...steps].sort(
    (a, b) =>
      Number(stored(a.id)?.y ?? 0) - Number(stored(b.id)?.y ?? 0) ||
      Number(stored(a.id)?.x ?? 0) - Number(stored(b.id)?.x ?? 0) ||
      index.get(a.id)! - index.get(b.id)!,
  ))
    layers[rank.get(step.id) ?? 0]!.push(step.id);

  // Les liens entre colonnes voisines ; un lien qui saute des colonnes y laisse un nœud fictif par colonne.
  const hops: Hop[][] = Array.from({ length: Math.max(0, ranks - 1) }, () => []);
  for (const step of steps)
    for (const parent of parents.get(step.id) ?? []) {
      const from = rank.get(parent) ?? 0;
      const to = rank.get(step.id) ?? 0;
      if (to <= from) continue; // cycle : la validation le signale, rien à ranger
      let previous = parent;
      for (let r = from + 1; r < to; r += 1) {
        const dummy = `~${parent}>${step.id}#${r}`;
        layers[r]!.push(dummy);
        hops[r - 1]!.push({ from: previous, to: dummy });
        previous = dummy;
      }
      hops[to - 1]!.push({ from: previous, to: step.id });
    }

  const initialCrossings = totalCrossings(layers, hops);
  let best = layers.map((layer) => [...layer]);
  let bestCrossings = initialCrossings;
  const current = layers.map((layer) => [...layer]);
  for (let sweep = 0; sweep < SWEEPS && bestCrossings > 0; sweep += 1) {
    const down = sweep % 2 === 0;
    const order = down
      ? Array.from({ length: Math.max(0, ranks - 1) }, (_, r) => r + 1)
      : Array.from({ length: Math.max(0, ranks - 1) }, (_, r) => ranks - 2 - r);
    for (const r of order) {
      const neighbour = current[down ? r - 1 : r + 1]!;
      const at = new Map(neighbour.map((id, position) => [id, position]));
      const links = down ? hops[r - 1]! : hops[r]!;
      const layer = current[r]!;
      const own = new Map(layer.map((id, position) => [id, position]));
      const key = new Map(
        layer.map((id) => {
          const linked = links
            .filter((hop) => (down ? hop.to : hop.from) === id)
            .map((hop) => at.get(down ? hop.from : hop.to)!);
          return [
            id,
            linked.length > 0 ? linked.reduce((sum, value) => sum + value, 0) / linked.length : own.get(id)!,
          ] as const;
        }),
      );
      layer.sort((a, b) => key.get(a)! - key.get(b)! || own.get(a)! - own.get(b)!);
    }
    transpose(current, hops);
    const crossings = totalCrossings(current, hops);
    if (crossings < bestCrossings) {
      bestCrossings = crossings;
      best = current.map((layer) => [...layer]);
    }
  }
  return { layers: best, crossings: bestCrossings, initialCrossings };
}

/** Croisements entre deux colonnes voisines : paires de liens dont les extrémités s'inversent. */
function crossingsBetween(upper: readonly string[], lower: readonly string[], hops: readonly Hop[]): number {
  const a = new Map(upper.map((id, position) => [id, position]));
  const b = new Map(lower.map((id, position) => [id, position]));
  const pairs = hops.flatMap((hop) =>
    a.has(hop.from) && b.has(hop.to) ? [[a.get(hop.from)!, b.get(hop.to)!] as const] : [],
  );
  let count = 0;
  for (let i = 0; i < pairs.length; i += 1)
    for (let j = i + 1; j < pairs.length; j += 1)
      if ((pairs[i]![0] - pairs[j]![0]) * (pairs[i]![1] - pairs[j]![1]) < 0) count += 1;
  return count;
}

function totalCrossings(layers: readonly string[][], hops: readonly Hop[][]): number {
  return hops.reduce((sum, links, r) => sum + crossingsBetween(layers[r]!, layers[r + 1]!, links), 0);
}

/** Échange deux voisins d'une colonne tant que cela retire des croisements (deux passes au plus). */
function transpose(layers: string[][], hops: readonly Hop[][]): void {
  for (let pass = 0; pass < 2; pass += 1) {
    let improved = false;
    layers.forEach((layer, r) => {
      const local = () =>
        (r > 0 ? crossingsBetween(layers[r - 1]!, layer, hops[r - 1]!) : 0) +
        (r < layers.length - 1 ? crossingsBetween(layer, layers[r + 1]!, hops[r]!) : 0);
      for (let i = 0; i + 1 < layer.length; i += 1) {
        const before = local();
        [layer[i], layer[i + 1]] = [layer[i + 1]!, layer[i]!];
        if (local() < before) improved = true;
        else [layer[i], layer[i + 1]] = [layer[i + 1]!, layer[i]!];
      }
    });
    if (!improved) return;
  }
}

/**
 * La mise en page des étapes. `maxRows` : au-delà, une colonne se replie en sous-colonnes en quinconce (le
 * résumé choisit la valeur qui fait tenir le graphe au plus grand zoom, `fittedLayout`).
 */
export function layeredLayout(
  steps: readonly EditorStep[],
  sizeOf: (id: string) => Size,
  { maxRows = Infinity }: { maxRows?: number } = {},
): GraphLayout {
  const { layers, crossings, initialCrossings } = orderLayers(steps);
  const { parents } = graphOf(steps);
  const real = new Set(steps.map((step) => step.id));
  const top = new Map<string, number>();
  const left = new Map<string, number>();
  const center = (id: string) => top.get(id)! + sizeOf(id).height / 2;
  let x = 0;
  for (const layer of layers) {
    const ids = layer.filter((id) => real.has(id));
    if (ids.length === 0) continue;
    const columns = ids.length > maxRows ? Math.ceil(ids.length / Math.max(1, maxRows)) : 1;
    const columnWidth = Math.max(...ids.map((id) => sizeOf(id).width));
    const desired = ids.map((id) => {
      const placed = (parents.get(id) ?? []).filter((parent) => top.has(parent));
      return placed.length > 0
        ? placed.reduce((sum, parent) => sum + center(parent), 0) / placed.length
        : Number.NaN;
    });
    if (columns === 1) {
      // Sans parent placé : à la suite de la précédente.
      let next = 0;
      const targets = ids.map((id, position) => {
        const height = sizeOf(id).height;
        const value = Number.isNaN(desired[position]!) ? next + height / 2 : desired[position]!;
        next = value + height / 2 + ROW_GAP;
        return value;
      });
      stack(ids, targets, sizeOf, top);
      ids.forEach((id) => left.set(id, x));
    } else {
      zigzag(ids, columns, sizeOf, top);
      ids.forEach((id, position) => left.set(id, x + (position % columns) * (columnWidth + SUBCOLUMN_GAP)));
      // La colonne repliée vise, en bloc, le centre de ses parents.
      const wanted = desired.filter((value) => !Number.isNaN(value));
      if (wanted.length > 0) {
        const shift =
          wanted.reduce((sum, value) => sum + value, 0) / wanted.length -
          ids.reduce((sum, id) => sum + center(id), 0) / ids.length;
        ids.forEach((id) => top.set(id, top.get(id)! + shift));
      }
    }
    x += columns * columnWidth + (columns - 1) * SUBCOLUMN_GAP + LAYER_GAP;
  }

  const minY = Math.min(0, ...top.values());
  const positions = new Map<string, XY>();
  let width = 0;
  let height = 0;
  for (const step of steps) {
    if (!top.has(step.id)) continue;
    const position = { x: left.get(step.id)!, y: top.get(step.id)! - minY };
    positions.set(step.id, position);
    width = Math.max(width, position.x + sizeOf(step.id).width);
    height = Math.max(height, position.y + sizeOf(step.id).height);
  }
  return { positions, width, height, crossings, initialCrossings };
}

/**
 * Empile une colonne dans l'ordre donné, chaque carte au plus près du centre visé, sans recouvrement : balayage
 * de haut en bas, puis recentrage de la colonne entière (l'écart moyen).
 */
function stack(
  ids: readonly string[],
  centers: readonly number[],
  sizeOf: (id: string) => Size,
  top: Map<string, number>,
): void {
  const heights = ids.map((id) => sizeOf(id).height);
  const wanted = centers.map((value, position) => value - heights[position]! / 2);
  const tops: number[] = [];
  wanted.forEach((value, position) =>
    tops.push(
      position === 0 ? value : Math.max(value, tops[position - 1]! + heights[position - 1]! + ROW_GAP),
    ),
  );
  const shift = tops.reduce((sum, value, position) => sum + (wanted[position]! - value), 0) / tops.length;
  ids.forEach((id, position) => top.set(id, tops[position]! + shift));
}

/**
 * Une colonne repliée en `columns` sous-colonnes, l'ordre courant en zigzag (1re carte à gauche, 2e à droite…).
 * Chaque carte descend jusqu'à ce que (a) elle ne recouvre pas la précédente de sa sous-colonne, (b) la ligne
 * centrale d'aucune carte d'une AUTRE sous-colonne ne la traverse, (c) sa propre ligne centrale ne traverse aucune
 * carte d'une autre sous-colonne : les liens entrent et sortent à mi-hauteur, ils passent donc entre les cartes.
 */
function zigzag(
  ids: readonly string[],
  columns: number,
  sizeOf: (id: string) => Size,
  top: Map<string, number>,
): void {
  const tops: number[] = [];
  const heights = ids.map((id) => sizeOf(id).height);
  ids.forEach((_, i) => {
    const height = heights[i]!;
    let y = i === 0 ? 0 : tops[i - 1]! + 1;
    if (i >= columns) y = Math.max(y, tops[i - columns]! + heights[i - columns]! + ROW_GAP);
    for (let attempt = 0; attempt < 4 * ids.length; attempt += 1) {
      let moved = false;
      for (let j = 0; j < i; j += 1) {
        if (j % columns === i % columns) continue;
        const line = tops[j]! + heights[j]! / 2;
        if (line > y - LINE_MARGIN && line < y + height + LINE_MARGIN) {
          y = line + LINE_MARGIN;
          moved = true;
        }
        const own = y + height / 2;
        if (own > tops[j]! - LINE_MARGIN && own < tops[j]! + heights[j]! + LINE_MARGIN) {
          y = tops[j]! + heights[j]! + LINE_MARGIN - height / 2;
          moved = true;
        }
      }
      if (!moved) break;
    }
    tops.push(y);
  });
  ids.forEach((id, position) => top.set(id, tops[position]!));
}

/**
 * La mise en page qui fait tenir le graphe dans `frame` au plus grand zoom : d'un seul tenant, ou les rangs
 * longs repliés en sous-colonnes (6, 4 ou 3 cartes de haut). À zoom égal (à 2 % près), la moins repliée.
 */
export function fittedLayout(
  steps: readonly EditorStep[],
  sizeOf: (id: string) => Size,
  frame: Size,
): GraphLayout & { zoom: number } {
  const tallest = Math.max(
    0,
    ...orderLayers(steps).layers.map((layer) => layer.filter((id) => !id.startsWith('~')).length),
  );
  let best: (GraphLayout & { zoom: number }) | undefined;
  for (const maxRows of [Infinity, 6, 4, 3]) {
    if (maxRows !== Infinity && tallest <= maxRows) continue;
    const layout = layeredLayout(steps, sizeOf, { maxRows });
    const zoom = zoomToFit(layout, frame);
    if (!best || zoom > best.zoom * 1.02) best = { ...layout, zoom };
  }
  return best ?? { ...layeredLayout(steps, sizeOf), zoom: 1 };
}

/** Le zoom qui fait tenir `layout` dans `frame` (marge de 6 % de chaque côté), plafonné à 1. */
export const zoomToFit = (layout: Pick<GraphLayout, 'width' | 'height'>, frame: Size): number =>
  Math.min(
    1,
    (frame.width * 0.88) / Math.max(layout.width, 1),
    (frame.height * 0.88) / Math.max(layout.height, 1),
  );

/**
 * Où descend chaque lien `smoothstep` (`stepPosition`, 0 = à la source, 1 = à la cible) : dans l'écart LIBRE —
 * entre deux colonnes de cartes — le plus proche du milieu, tel que ni ses traits horizontaux (à mi-hauteur de la
 * source, puis de la cible) ni son trait vertical ne passent sous une autre carte. Sans écart libre, celui qui en
 * traverse le moins.
 */
export function edgeRoutes(
  edges: readonly { id: string; source: string; target: string }[],
  boxes: ReadonlyMap<string, Box>,
): Map<string, number> {
  const routes = new Map<string, number>();
  const all = [...boxes];
  for (const edge of edges) {
    const s = boxes.get(edge.source);
    const t = boxes.get(edge.target);
    if (!s || !t) continue;
    const sx = s.x + s.width;
    const tx = t.x;
    if (tx - sx < 2 * LINE_MARGIN) continue;
    const sy = s.y + s.height / 2;
    const ty = t.y + t.height / 2;
    const obstacles = all.flatMap(([id, box]) => (id === edge.source || id === edge.target ? [] : [box]));
    // Les écarts verticaux libres entre `sx` et `tx` : leur milieu est un point de descente candidat.
    const spans = obstacles
      .filter((box) => box.x < tx && box.x + box.width > sx)
      .map(
        (box) => [Math.max(sx, box.x - LINE_MARGIN), Math.min(tx, box.x + box.width + LINE_MARGIN)] as const,
      )
      .sort((a, b) => a[0] - b[0]);
    const candidates: number[] = [];
    let cursor = sx;
    for (const [from, to] of spans) {
      if (from > cursor + LINE_MARGIN) candidates.push((cursor + from) / 2);
      cursor = Math.max(cursor, to);
    }
    if (tx > cursor + LINE_MARGIN) candidates.push((cursor + tx) / 2);
    if (candidates.length === 0) candidates.push((sx + tx) / 2);
    const middle = (sx + tx) / 2;
    const hits = (X: number) =>
      obstacles.filter(
        (box) =>
          crossesHorizontal(box, sy, sx, X) ||
          crossesVertical(box, X, sy, ty) ||
          crossesHorizontal(box, ty, X, tx),
      ).length;
    const best = candidates
      .map((X) => ({ X, cost: hits(X), distance: Math.abs(X - middle) }))
      .sort((a, b) => a.cost - b.cost || a.distance - b.distance)[0]!;
    routes.set(edge.id, (best.X - sx) / (tx - sx));
  }
  return routes;
}

const crossesHorizontal = (box: Box, y: number, x1: number, x2: number) =>
  y > box.y - 1 &&
  y < box.y + box.height + 1 &&
  Math.max(x1, x2) > box.x &&
  Math.min(x1, x2) < box.x + box.width;
const crossesVertical = (box: Box, x: number, y1: number, y2: number) =>
  x > box.x - 1 &&
  x < box.x + box.width + 1 &&
  Math.max(y1, y2) > box.y &&
  Math.min(y1, y2) < box.y + box.height;

/** Les boîtes des étapes à leurs positions. */
export const boxesOf = (positions: ReadonlyMap<string, XY>, sizeOf: (id: string) => Size): Map<string, Box> =>
  new Map([...positions].map(([id, { x, y }]) => [id, { x, y, ...sizeOf(id) }]));

/**
 * Éditeur : les positions enregistrées sont-elles à refaire ? Oui si une étape n'en a pas, ou si deux cartes se
 * recouvrent à leur taille estimée (pastilles comprises) — la forme du graphe jugé illisible en prod le 2026-11-08.
 */
export function needsAutoLayout(steps: readonly EditorStep[], sizeOf: (id: string) => Size): boolean {
  const boxes: Box[] = [];
  for (const step of steps) {
    const position = step.task.position;
    const x = Number(position?.x);
    const y = Number(position?.y);
    if (!position || !Number.isFinite(x) || !Number.isFinite(y)) return true;
    boxes.push({ x, y, ...sizeOf(step.id) });
  }
  return boxes.some((a, index) =>
    boxes
      .slice(index + 1)
      .some(
        (b) => a.x < b.x + b.width && b.x < a.x + a.width && a.y < b.y + b.height && b.y < a.y + a.height,
      ),
  );
}
