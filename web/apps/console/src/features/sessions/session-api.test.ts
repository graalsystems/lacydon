// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { isStarting, renderOutput } from './session-api';

describe('outputs of a cell (nbformat)', () => {
  it('a stdout or stderr stream keeps its nature and is glued back if it arrives in chunks', () => {
    expect(renderOutput({ output_type: 'stream', name: 'stdout', text: ['4', '2\n'] })).toEqual({
      kind: 'stdout',
      text: '42\n',
    });
    expect(renderOutput({ output_type: 'stream', name: 'stderr', text: 'attention' }).kind).toBe('stderr');
  });

  it('a result is read in its text/plain fallback, never as HTML', () => {
    expect(
      renderOutput({ output_type: 'execute_result', data: { 'text/plain': '42', 'text/html': '<b>42</b>' } }),
    ).toEqual({ kind: 'result', text: '42' });
  });

  it('an error returns its traceback without IPython’s ANSI sequences', () => {
    const rendered = renderOutput({
      output_type: 'error',
      ename: 'ZeroDivisionError',
      evalue: 'division by zero',
      traceback: ['\u001b[0;31mZeroDivisionError\u001b[0m: division by zero'],
    });
    expect(rendered).toEqual({ kind: 'error', text: 'ZeroDivisionError: division by zero' });
    expect(renderOutput({ output_type: 'error', ename: 'NameError', evalue: 'x' }).text).toBe('NameError: x');
  });

  it('a session is starting as long as its state is unknown or in progress', () => {
    expect(isStarting(undefined)).toBe(true);
    expect(isStarting('starting')).toBe(true);
    expect(isStarting('unknown')).toBe(true);
    expect(isStarting('running')).toBe(false);
  });
});
