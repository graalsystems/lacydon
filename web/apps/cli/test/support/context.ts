// SPDX-License-Identifier: Apache-2.0
import { mkdtempSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import type { Context, Run } from '../../src/context.ts';

export type TestContext = Context & { stdout: () => string; stderr: () => string; opened: string[] };

/** Un contexte isolé : $HOME et $TMPDIR jetables, sorties capturées, attentes instantanées. */
export function testContext(overrides: Partial<Context> = {}): TestContext {
  const home = mkdtempSync(join(tmpdir(), 'graal-cli-test-'));
  const tmp = mkdtempSync(join(tmpdir(), 'graal-cli-tmp-'));
  let out = '';
  let err = '';
  const opened: string[] = [];
  const run: Run = async () => ({ code: 0, stdout: '', stderr: '' });
  const ctx: Context = {
    env: { TMPDIR: tmp, ...overrides.env },
    out: (text) => (out += text),
    err: (text) => (err += text),
    fetch: globalThis.fetch.bind(globalThis),
    run,
    openBrowser: async (url) => {
      opened.push(url);
      return true;
    },
    now: () => Date.now(),
    sleep: async () => undefined,
    platform: 'linux',
    uid: typeof process.getuid === 'function' ? process.getuid() : undefined,
    home,
    ...overrides,
  };
  if (overrides.env) ctx.env = { TMPDIR: tmp, ...overrides.env };
  return Object.assign(ctx, { stdout: () => out, stderr: () => err, opened });
}
