// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import type { ContractTask } from '@/api/contract';
import {
  boxesOf,
  edgeRoutes,
  estimatedStepSize,
  fittedLayout,
  layeredLayout,
  needsAutoLayout,
  orderLayers,
  zoomToFit,
  type Box,
  type GraphLayout,
  type Size,
} from './graph-layout';
import { C360_CONNECTIONS, C360_JOBS, C360_STEPS } from './c360-fixture.test-data';
import { ioRowsOf, workflowIo } from './step-io';
import { stepEdges, type EditorStep } from './workflow-graph';

/**
 * Layout of the STEPS alone (redesign of 2026-11-08) on the production `c360-refresh` workflow:
 * cards with chips (one row of sources, one of destinations), status footer, saved positions that
 * overlap.
 */
const IO = workflowIo(C360_STEPS, C360_JOBS, C360_CONNECTIONS);
const sizeOf = (id: string): Size => estimatedStepSize(true, ioRowsOf(IO.byStep.get(id)));

const overlaps = (a: Box, b: Box) =>
  a.x < b.x + b.width && b.x < a.x + a.width && a.y < b.y + b.height && b.y < a.y + a.height;

function collisions(boxes: ReadonlyMap<string, Box>): string[] {
  const entries = [...boxes];
  const found: string[] = [];
  entries.forEach(([a, boxA], index) =>
    entries.slice(index + 1).forEach(([b, boxB]) => overlaps(boxA, boxB) && found.push(`${a} × ${b}`)),
  );
  return found;
}

/**
 * The links of which one segment (horizontal at the source, vertical, horizontal at the target) passes under
 * another card.
 */
function edgesUnderCards(steps: readonly EditorStep[], layout: GraphLayout, size = sizeOf): string[] {
  const boxes = boxesOf(layout.positions, size);
  const edges = stepEdges(steps);
  const routes = edgeRoutes(edges, boxes);
  const found: string[] = [];
  for (const edge of edges) {
    const s = boxes.get(edge.source)!;
    const t = boxes.get(edge.target)!;
    const sx = s.x + s.width;
    const tx = t.x;
    const sy = s.y + s.height / 2;
    const ty = t.y + t.height / 2;
    const X = sx + (routes.get(edge.id) ?? 0.5) * (tx - sx);
    for (const [id, box] of boxes) {
      if (id === edge.source || id === edge.target) continue;
      const inY = (y: number) => y > box.y && y < box.y + box.height;
      const inX = (x: number) => x > box.x && x < box.x + box.width;
      const spanX = (a: number, b: number) => Math.max(a, b) > box.x && Math.min(a, b) < box.x + box.width;
      const spanY = (a: number, b: number) => Math.max(a, b) > box.y && Math.min(a, b) < box.y + box.height;
      if ((inY(sy) && spanX(sx, X)) || (inX(X) && spanY(sy, ty)) || (inY(ty) && spanX(X, tx)))
        found.push(`${edge.id} sub ${id}`);
    }
  }
  return found;
}

const xOf = (layout: GraphLayout, name: string) =>
  layout.positions.get(C360_STEPS.find((step) => step.task.name === name)!.id)!.x;

describe('layered layout of the steps of a workflow (c360-refresh)', () => {
  it('positions saved in prod overlap once the pills are set: the editor redoes them', () => {
    expect(needsAutoLayout(C360_STEPS, sizeOf)).toBe(true);
    const layout = layeredLayout(C360_STEPS, sizeOf);
    const placed = C360_STEPS.map((step) => ({
      ...step,
      task: { ...step.task, position: layout.positions.get(step.id)! },
    }));
    expect(needsAutoLayout(placed, sizeOf)).toBe(false);
    // A step without a position: to be redone too.
    expect(needsAutoLayout([...placed, { id: 'x', task: { name: 'x', type: 'job' } }], sizeOf)).toBe(true);
  });

  for (const maxRows of [Infinity, 6, 4, 3])
    it(`no card on another, no link under a card (columns of at most ${maxRows})`, () => {
      const layout = layeredLayout(C360_STEPS, sizeOf, { maxRows });
      expect(layout.positions.size).toBe(C360_STEPS.length);
      expect(collisions(boxesOf(layout.positions, sizeOf))).toEqual([]);
      expect(edgesUnderCards(C360_STEPS, layout)).toEqual([]);
      // The flow goes from left to right: extractions, condition, transformation, policies.
      expect(xOf(layout, 'extract-contracts')).toBeLessThan(xOf(layout, 'critical-sources'));
      expect(xOf(layout, 'critical-sources')).toBeLessThan(xOf(layout, 'transform'));
      expect(xOf(layout, 'transform')).toBeLessThan(xOf(layout, 'policies'));
    });

  it('no crossing on the c360 workflow, neither before nor after', () => {
    const { crossings } = layeredLayout(C360_STEPS, sizeOf);
    expect(crossings).toBe(0);
  });

  it('a folded column is staggered: the condition stays in the middle of its parents', () => {
    const layout = layeredLayout(C360_STEPS, sizeOf, { maxRows: 4 });
    const extracts = C360_STEPS.slice(0, 8).map((step) => layout.positions.get(step.id)!);
    expect(new Set(extracts.map((position) => position.x)).size).toBe(2);
    const centers = C360_STEPS.slice(0, 8).map(
      (step) => layout.positions.get(step.id)!.y + sizeOf(step.id).height / 2,
    );
    const condition = layout.positions.get('step-9')!.y + sizeOf('step-9').height / 2;
    const mean = centers.reduce((sum, value) => sum + value, 0) / centers.length;
    expect(Math.abs(condition - mean)).toBeLessThan(1);
  });

  it('the summary chooses the shape that holds at the largest zoom', () => {
    const wide = fittedLayout(C360_STEPS, sizeOf, { width: 1200, height: 760 });
    const straight = layeredLayout(C360_STEPS, sizeOf);
    expect(wide.zoom).toBeGreaterThanOrEqual(zoomToFit(straight, { width: 1200, height: 760 }));
    expect(collisions(boxesOf(wide.positions, sizeOf))).toEqual([]);
    expect(edgesUnderCards(C360_STEPS, wide)).toEqual([]);
    // A 14 px name stays readable (≥ 9 px on screen) at the fit zoom of a 1,200 × 760 frame.
    expect(14 * wide.zoom).toBeGreaterThanOrEqual(9);
  });
});

describe('crossing reduction', () => {
  it('columns arranged backwards by the user are put back in order (3 crossings → 0)', () => {
    const tasks: ContractTask[] = [
      { name: 'a', type: 'job', position: { x: 0, y: 0 } },
      { name: 'b', type: 'job', position: { x: 0, y: 100 } },
      { name: 'c', type: 'job', position: { x: 0, y: 200 } },
      { name: 'x', type: 'job', depends: ['c'], position: { x: 300, y: 0 } },
      { name: 'y', type: 'job', depends: ['b'], position: { x: 300, y: 100 } },
      { name: 'z', type: 'job', depends: ['a'], position: { x: 300, y: 200 } },
    ];
    const steps = tasks.map((task, index) => ({ id: `s-${index + 1}`, task }));
    const result = orderLayers(steps);
    expect(result.initialCrossings).toBe(3);
    expect(result.crossings).toBe(0);
    const layout = layeredLayout(steps, () => ({ width: 232, height: 60 }));
    expect(layout.crossings).toBeLessThan(layout.initialCrossings);
  });

  it('a link that skips a column goes through a dummy node and does not cross for nothing', () => {
    // The shape of `conso-complete`: a sensor that waits for nothing, joined by the LAST step.
    const tasks: ContractTask[] = [
      { name: 'list', type: 'http' },
      { name: 'wait', type: 'wait' },
      { name: 'extract', type: 'job', depends: ['list'] },
      { name: 'resume', type: 'agent', depends: ['extract'] },
      { name: 'controle', type: 'catalog', depends: ['extract'] },
      { name: 'validation', type: 'approval', depends: ['resume', 'controle'] },
      { name: 'publish', type: 'job', depends: ['validation', 'wait'] },
    ];
    const steps = tasks.map((task, index) => ({ id: `s-${index + 1}`, task }));
    const size = (id: string) => ({ width: 232, height: id === 's-3' ? 120 : 64 });
    const layout = layeredLayout(steps, size);
    expect(layout.crossings).toBe(0);
    expect(collisions(boxesOf(layout.positions, size))).toEqual([]);
    expect(edgesUnderCards(steps, layout, size)).toEqual([]);
  });

  it('a cycle, steps without dependency, an empty graph: always placed, no overlap', () => {
    const steps: EditorStep[] = [
      { id: 's-1', task: { name: 'a', type: 'job' } },
      { id: 's-2', task: { name: 'b', type: 'job', depends: ['a'] } },
      { id: 's-3', task: { name: 'c', type: 'job', depends: ['d'] } },
      { id: 's-4', task: { name: 'd', type: 'job', depends: ['c'] } },
      { id: 's-5', task: { name: 'e', type: 'job' } },
    ];
    const size = () => ({ width: 232, height: 80 });
    const result = layeredLayout(steps, size);
    expect(result.positions.size).toBe(steps.length);
    expect(collisions(boxesOf(result.positions, size))).toEqual([]);
    expect(layeredLayout([], size)).toMatchObject({ width: 0, height: 0 });
  });
});
