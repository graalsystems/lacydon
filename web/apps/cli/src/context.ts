// SPDX-License-Identifier: Apache-2.0
import { spawn } from 'node:child_process';
import { homedir } from 'node:os';

/** Résultat d'un programme lancé SANS shell (argv en tableau : aucune interprétation). */
export type RunResult = { code: number | null; stdout: string; stderr: string; error?: Error };

export type Run = (
  command: string,
  args: readonly string[],
  options?: { env?: NodeJS.ProcessEnv; timeoutMs?: number },
) => Promise<RunResult>;

/**
 * Tout ce que la CLI touche du monde extérieur, injectable pour les tests : l'environnement, les deux
 * flux de sortie, le réseau, les programmes du poste, l'horloge.
 *
 * Règle de sortie : **stdout ne porte que ce qu'un script consomme** (les `export KRB5_…` de `kinit`, le
 * JSON de `whoami --json`) ; tout message humain va sur stderr. Aucun jeton n'est jamais écrit sur l'un
 * ou l'autre.
 */
export type Context = {
  env: NodeJS.ProcessEnv;
  out: (text: string) => void;
  err: (text: string) => void;
  fetch: typeof fetch;
  run: Run;
  /** Ouvre une URL dans le navigateur ; rend faux si rien n'a pu être lancé. */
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
      // stdin fermé : kinit ne doit jamais attendre un mot de passe (un principal sso n'en a pas).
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

/** Le navigateur du poste, par le lanceur du système, sans shell. Échec silencieux : l'URL est affichée. */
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
