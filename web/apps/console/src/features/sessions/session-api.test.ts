// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { isStarting, renderOutput } from './session-api';

describe('sorties d’une cellule (nbformat)', () => {
  it('un flux stdout ou stderr garde sa nature et se recolle s’il arrive en morceaux', () => {
    expect(renderOutput({ output_type: 'stream', name: 'stdout', text: ['4', '2\n'] })).toEqual({
      kind: 'stdout',
      text: '42\n',
    });
    expect(renderOutput({ output_type: 'stream', name: 'stderr', text: 'attention' }).kind).toBe('stderr');
  });

  it('un résultat se lit dans son repli text/plain, jamais en HTML', () => {
    expect(
      renderOutput({ output_type: 'execute_result', data: { 'text/plain': '42', 'text/html': '<b>42</b>' } }),
    ).toEqual({ kind: 'result', text: '42' });
  });

  it('une erreur rend son traceback sans les séquences ANSI d’IPython', () => {
    const rendered = renderOutput({
      output_type: 'error',
      ename: 'ZeroDivisionError',
      evalue: 'division by zero',
      traceback: ['\u001b[0;31mZeroDivisionError\u001b[0m: division by zero'],
    });
    expect(rendered).toEqual({ kind: 'error', text: 'ZeroDivisionError: division by zero' });
    expect(renderOutput({ output_type: 'error', ename: 'NameError', evalue: 'x' }).text).toBe('NameError: x');
  });

  it('une session démarre tant que son état est inconnu ou en cours', () => {
    expect(isStarting(undefined)).toBe(true);
    expect(isStarting('starting')).toBe(true);
    expect(isStarting('unknown')).toBe(true);
    expect(isStarting('running')).toBe(false);
  });
});
