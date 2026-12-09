// SPDX-License-Identifier: Apache-2.0
import { chmodSync, readdirSync, readFileSync, statSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';
import { CliError, EXIT } from '../src/errors.ts';
import { configDir, loadSession, saveSession, type Session, sessionPath } from '../src/store.ts';
import { testContext } from './support/context.ts';

const SESSION: Session = {
  version: 1,
  apiUrl: 'https://app.example.com/api/v1',
  tenant: 'acme',
  realm: 'acme-realm',
  issuer: 'https://identity.example.com/realms/acme-realm',
  clientId: 'graal-cli',
  tokenEndpoint: 'https://identity.example.com/realms/acme-realm/protocol/openid-connect/token',
  accessToken: 'access-secret',
  accessExpiresAt: Date.now() + 60_000,
  refreshToken: 'refresh-secret',
  refreshExpiresAt: Date.now() + 1_800_000,
};

const mode = (path: string) => statSync(path).mode & 0o777;

describe('rangement des jetons', () => {
  it('session dans $XDG_CONFIG_HOME/graal/session.json : fichier 0600, répertoire 0700, quel que soit le umask', async () => {
    const ctx = testContext();
    ctx.env['XDG_CONFIG_HOME'] = join(ctx.home, 'xdg');
    const previous = process.umask(0o000);
    try {
      const path = await saveSession(ctx, SESSION);
      expect(path).toBe(join(ctx.home, 'xdg', 'graal', 'session.json'));
      expect(mode(path)).toBe(0o600);
      expect(mode(configDir(ctx))).toBe(0o700);
    } finally {
      process.umask(previous);
    }
    // Aucun fichier temporaire laissé derrière l'écriture atomique.
    expect(readdirSync(configDir(ctx))).toEqual(['session.json']);
    expect(JSON.parse(readFileSync(sessionPath(ctx), 'utf8'))).toEqual(SESSION);
    expect(await loadSession(ctx)).toEqual(SESSION);
  });

  it('sans XDG_CONFIG_HOME : ~/.config/graal ; un XDG relatif est ignoré', async () => {
    const ctx = testContext();
    expect(configDir(ctx)).toBe(join(ctx.home, '.config', 'graal'));
    ctx.env['XDG_CONFIG_HOME'] = 'relatif';
    expect(configDir(ctx)).toBe(join(ctx.home, '.config', 'graal'));
  });

  it('un répertoire existant trop ouvert est refermé en 0700', async () => {
    const ctx = testContext();
    await saveSession(ctx, SESSION);
    chmodSync(configDir(ctx), 0o755);
    await saveSession(ctx, SESSION);
    expect(mode(configDir(ctx))).toBe(0o700);
  });

  it('un fichier de session lisible par les autres est REFUSÉ (code 3), comme ssh', async () => {
    const ctx = testContext();
    await saveSession(ctx, SESSION);
    chmodSync(sessionPath(ctx), 0o644);
    const error = await loadSession(ctx).catch((e: unknown) => e as CliError);
    expect(error).toBeInstanceOf(CliError);
    expect((error as CliError).exitCode).toBe(EXIT.login);
    expect((error as CliError).message).toContain('readable by other users');
    expect((error as CliError).message).not.toContain('refresh-secret');
  });

  it('pas de session : undefined ; un fichier illisible : code 3', async () => {
    const ctx = testContext();
    expect(await loadSession(ctx)).toBeUndefined();
    await saveSession(ctx, { ...SESSION, accessToken: '' });
    expect(((await loadSession(ctx).catch((e: unknown) => e)) as CliError).exitCode).toBe(EXIT.login);
  });
});
