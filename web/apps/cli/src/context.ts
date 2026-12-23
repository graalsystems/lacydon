// SPDX-License-Identifier: Apache-2.0
import { spawn } from 'node:child_process';
import { homedir } from 'node:os';

/** Result of a program launched WITHOUT a shell (argv as an array: no interpretation). */
export type RunResult = { code: number | null; stdout: string; stderr: string; error?: Error };

export type Run = (
  command: string,
  args: readonly string[],
  options?: { env?: NodeJS.ProcessEnv; timeoutMs?: number },
) => Promise<RunResult>;

/**
 * Everything the CLI touches in the outside world, injectable for tests: the environment, the two
 * output streams, the network, the workstation programs, the clock.
 *
 * Output rule: **stdout only carries what a script consumes** (the `export KRB5_…` of `kinit`, the
 * JSON of `whoami --json`); every human message goes to stderr. No token is ever written to either
 * one.
 */
export type Context = {
  env: NodeJS.ProcessEnv;
  out: (text: string) => void;
  err: (text: string) => void;
  fetch: typeof fetch;
  run: Run;
  /** Opens a URL in the browser; returns false if nothing could be launched. */
  openBrowser: (url: string) => Promise<boolean>;
  now: () => number;
  sleep: (ms: number) => Promise<void>;
  platform: NodeJS.Platform;
  uid: number | undefined;
  home: string;
};

export const runProgram: Run = (command, args, options = {}) =>
  new Promise((resolve) => {
    let stdout = '';
    let stderr = '';
    let settled = false;
    const child = spawn(command, [...args], {
      env: options.env ?? process.env,
      // stdin closed: kinit must never wait for a password (an sso principal has none).
      stdio: ['ignore', 'pipe', 'pipe'],
      shell: false,
      windowsHide: true,
    });
    const timer =
      options.timeoutMs === undefined
        ? undefined
        : setTimeout(() => child.kill('SIGTERM'), options.timeoutMs);
    const done = (result: RunResult) => {
      if (settled) return;
      settled = true;
      if (timer) clearTimeout(timer);
      resolve(result);
    };
    child.stdout.setEncoding('utf8').on('data', (chunk: string) => (stdout += chunk));
    child.stderr.setEncoding('utf8').on('data', (chunk: string) => (stderr += chunk));
    child.on('error', (error) => done({ code: null, stdout, stderr, error }));
    child.on('close', (code) => done({ code, stdout, stderr }));
  });

/** The workstation browser, through the system launcher, without a shell. Silent failure: the URL is displayed. */
export async function openWithSystem(
  url: string,
  platform: NodeJS.Platform = process.platform,
): Promise<boolean> {
  const command = platform === 'darwin' ? 'open' : platform === 'linux' ? 'xdg-open' : undefined;
  if (!command) return false;
  return new Promise((resolve) => {
    try {
      const child = spawn(command, [url], { stdio: 'ignore', detached: true, shell: false });
      child.on('error', () => resolve(false));
      child.on('spawn', () => {
        child.unref();
        resolve(true);
      });
    } catch {
      resolve(false);
    }
  });
}

export function processContext(): Context {
  return {
    env: process.env,
    out: (text) => process.stdout.write(text),
    err: (text) => process.stderr.write(text),
    fetch: globalThis.fetch.bind(globalThis),
    run: runProgram,
    openBrowser: (url) => openWithSystem(url),
    now: () => Date.now(),
    sleep: (ms) => new Promise((resolve) => setTimeout(resolve, ms)),
    platform: process.platform,
    uid: typeof process.getuid === 'function' ? process.getuid() : undefined,
    home: homedir(),
  };
}
