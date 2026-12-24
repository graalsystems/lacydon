// SPDX-License-Identifier: Apache-2.0
import { computeLevels, NODE_WIDTH, type EditorStep } from './workflow-graph';

/**
 * LAYERED layout of a workflow graph — the STEPS alone, the control flow (feedback from Vincent of
 * 2026-11-08: connections as nodes mixed control flow and data flow; they are now
 * chips on the cards, `step-io.ts`).
 *
 * 1. **Ranks**: one column per depth (`computeLevels`).
 * 2. **Order** within each column (Sugiyama): a link that skips columns goes through dummy nodes, then
 *    a few alternating passes (down, up) arrange each column at the BARYCENTER of its neighbors, followed
 *    by neighbor swaps; we keep the order that crosses least (`crossings`).
 * 3. **Heights**: each step aims at the center of its parents; the column is stacked without overlap, MEASURED
 *    sizes included (chips, status footer). A column longer than `maxRows` folds into STAGGERED
 *    sub-columns: the line leaving a card passes between the cards of the neighboring sub-column,
 *    never under them.
 * 4. **Links** (`edgeRoutes`): each `smoothstep` link goes down in the FREE gap closest to the middle
 *    (`stepPosition`), where neither its two horizontal segments nor its vertical segment pass under a card.
 *
 * No dependency (neither dagre nor elk): a workflow graph has a few dozen steps.
 */
export type Size = { width: number; height: number };
export type Box = { x: number; y: number; width: number; height: number };
export type XY = { x: number; y: number };

export type GraphLayout = {
  positions: Map<string, XY>;
  width: number;
  height: number;
  /** Link crossings between neighboring columns, after reduction (dummy nodes included). */
  crossings: number;
  /** Crossings in the starting order (saved positions): what the reduction gained. */
  initialCrossings: number;
};

/** Header of a card (icon, name, target), borders included. */
export const STEP_HEADER_HEIGHT = 54;
/** A row of chips (`↓` sources, `↑` destinations), FIXED height. */
export const IO_ROW_HEIGHT = 24;
/** The block of rows: its rule and its margin. */
export const IO_BLOCK_PADDING = 9;
/** Footer of a card (status, fan-out, lock). */
export const STEP_FOOTER_HEIGHT = 37;

/** Gap between two columns (ranks), between two sub-columns of a folded rank, between two cards. */
const LAYER_GAP = 72;
const SUBCOLUMN_GAP = 40;
const ROW_GAP = 24;
/** Minimum distance between a link segment and a card it runs along. */
const LINE_MARGIN = 10;
const SWEEPS = 8;

/** Size of a card before measurement: header, chip rows, footer. */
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

/** A link between two NEIGHBORING columns (long links go through dummy nodes). */
type Hop = { from: string; to: string };

/**
 * The order of each column that crosses least: start = the order arranged by the user (saved
 * positions), then alternating barycenters and neighbor swaps. Also returns the crossings before and after.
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

  // The links between neighboring columns; a link that skips columns leaves a dummy node per column there.
  const hops: Hop[][] = Array.from({ length: Math.max(0, ranks - 1) }, () => []);
  for (const step of steps)
    for (const parent of parents.get(step.id) ?? []) {
      const from = rank.get(parent) ?? 0;
      const to = rank.get(step.id) ?? 0;
      if (to <= from) continue; // cycle: validation flags it, nothing to arrange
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

/** Crossings between two neighboring columns: pairs of links whose ends are inverted. */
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

/** Swaps two neighbors of a column as long as that removes crossings (two passes at most). */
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
 * The layout of the steps. `maxRows`: beyond it, a column folds into staggered sub-columns (the
 * summary picks the value that makes the graph fit at the largest zoom, `fittedLayout`).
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
      // No placed parent: after the previous one.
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
      // The folded column aims, as a block, at the center of its parents.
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
 * Stacks a column in the given order, each card as close as possible to the targeted center, without overlap:
 * top-to-bottom sweep, then recentering of the whole column (the mean offset).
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
 * A column folded into `columns` sub-columns, the current order in zigzag (1st card on the left, 2nd on the
 * right…). Each card goes down until (a) it does not overlap the previous one of its sub-column, (b) the
 * center line of no card of ANOTHER sub-column crosses it, (c) its own center line crosses no
 * card of another sub-column: links enter and leave at mid-height, so they pass between the cards.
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
 * The layout that makes the graph fit in `frame` at the largest zoom: in one piece, or with the long
 * ranks folded into sub-columns (6, 4 or 3 cards high). At equal zoom (within 2 %), the least folded one.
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

/** The zoom that makes `layout` fit in `frame` (6 % margin on each side), capped at 1. */
export const zoomToFit = (layout: Pick<GraphLayout, 'width' | 'height'>, frame: Size): number =>
  Math.min(
    1,
    (frame.width * 0.88) / Math.max(layout.width, 1),
    (frame.height * 0.88) / Math.max(layout.height, 1),
  );

/**
 * Where each `smoothstep` link goes down (`stepPosition`, 0 = at the source, 1 = at the target): in the
 * FREE gap — between two columns of cards — closest to the middle, such that neither its horizontal segments (at
 * mid-height of the source, then of the target) nor its vertical segment pass under another card. With no free
 * gap, the one that crosses the fewest.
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
    // The free vertical gaps between `sx` and `tx`: their middle is a candidate descent point.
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

/** The boxes of the steps at their positions. */
export const boxesOf = (positions: ReadonlyMap<string, XY>, sizeOf: (id: string) => Size): Map<string, Box> =>
  new Map([...positions].map(([id, { x, y }]) => [id, { x, y, ...sizeOf(id) }]));

/**
 * Editor: are the saved positions to be redone? Yes if a step has none, or if two cards
 * overlap at their estimated size (chips included) — the shape of the graph judged unreadable in
 * production on 2026-11-08.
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
