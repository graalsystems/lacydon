// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import {
  ConfigError,
  DEFAULT_MAX_BODY_BYTES,
  defaultAllowedHosts,
  hostnameOf,
  loadConfig,
  originOf,
} from '../src/config.ts';
import { checkHostAndOrigin } from '../src/transport/guard.ts';

/**
 * The configuration of the guards and their pure logic, without network. The end-to-end HTTP
 * behavior (403, 413, no call to the API) is in `http.test.ts`.
 */

const TENANTS = JSON.stringify([{ tenant: 't', realm: 't', clientId: 'c', clientSecret: 's' }]);
const config = (env: Record<string, string> = {}) =>
  loadConfig({ GRAAL_MCP_TENANTS: TENANTS, ...env } as NodeJS.ProcessEnv);

describe('reading names and origins', () => {
  it('hostnameOf ignores port and case, keeps the IPv6 brackets', () => {
    expect(hostnameOf('LocalHost:7332')).toBe('localhost');
    expect(hostnameOf('127.0.0.1')).toBe('127.0.0.1');
    expect(hostnameOf('[::1]:7332')).toBe('[::1]');
    expect(hostnameOf('mcp.example.com:443')).toBe('mcp.example.com');
  });

  it('hostnameOf refuses what is not a host', () => {
    for (const value of ['', ' ', 'http://x', 'a/b', 'user@host', 'a b', 'x?y']) {
      expect(hostnameOf(value), value).toBeUndefined();
    }
  });

  it('originOf canonicalizes, and refuses null and non http(s) schemes', () => {
    expect(originOf('https://Console.Example.com:443/path')).toBe('https://console.example.com');
    expect(originOf('http://127.0.0.1:5173')).toBe('http://127.0.0.1:5173');
    expect(originOf('null')).toBeUndefined();
    expect(originOf('file:///tmp/x.html')).toBeUndefined();
    expect(originOf('chrome-extension://abc')).toBeUndefined();
  });

  it('defaults: the loopback, plus the listening address if it is specific', () => {
    expect(defaultAllowedHosts('127.0.0.1')).toEqual(['localhost', '127.0.0.1', '[::1]']);
    expect(defaultAllowedHosts('::1')).toEqual(['localhost', '127.0.0.1', '[::1]']);
    expect(defaultAllowedHosts('10.0.0.5')).toEqual(['localhost', '127.0.0.1', '[::1]', '10.0.0.5']);
    expect(defaultAllowedHosts('0.0.0.0')).toEqual(['localhost', '127.0.0.1', '[::1]']);
    expect(defaultAllowedHosts('::')).toEqual(['localhost', '127.0.0.1', '[::1]']);
  });
});

describe('loadConfig: guard variables', () => {
  it('with nothing: loopback, no origin, 1 MiB', () => {
    const loaded = config();
    expect(loaded.allowedHosts).toEqual(['localhost', '127.0.0.1', '[::1]']);
    expect(loaded.allowedHostsDeclared).toBe(false);
    expect(loaded.allowedOrigins).toEqual([]);
    expect(loaded.maxBodyBytes).toBe(DEFAULT_MAX_BODY_BYTES);
    expect(DEFAULT_MAX_BODY_BYTES).toBe(1_048_576);
  });

  it('GRAAL_MCP_ALLOWED_HOSTS replaces the defaults, normalized and deduplicated', () => {
    const loaded = config({
      GRAAL_MCP_ALLOWED_HOSTS: 'MCP.example.com:443, mcp.example.com ,graal-mcp.graal.svc',
    });
    expect(loaded.allowedHosts).toEqual(['mcp.example.com', 'graal-mcp.graal.svc']);
    expect(loaded.allowedHostsDeclared).toBe(true);
  });

  it('GRAAL_MCP_ALLOWED_HOSTS=* is refused: the guard cannot be disabled', () => {
    expect(() => config({ GRAAL_MCP_ALLOWED_HOSTS: '*' })).toThrow(ConfigError);
    expect(() => config({ GRAAL_MCP_ALLOWED_HOSTS: 'http://mcp.example.com' })).toThrow(/not a host name/);
  });

  it('GRAAL_MCP_ALLOWED_ORIGINS: canonicalized origins; *, null and paths are refused', () => {
    expect(config({ GRAAL_MCP_ALLOWED_ORIGINS: 'https://Console.example.com/' }).allowedOrigins).toEqual([
      'https://console.example.com',
    ]);
    for (const bad of ['*', 'null', 'console.example.com', 'file:///x']) {
      expect(() => config({ GRAAL_MCP_ALLOWED_ORIGINS: bad }), bad).toThrow(ConfigError);
    }
  });

  it('GRAAL_MCP_MAX_BODY_BYTES: strictly positive integer', () => {
    expect(config({ GRAAL_MCP_MAX_BODY_BYTES: '2048' }).maxBodyBytes).toBe(2048);
    for (const bad of ['0', '-1', '1.5', 'un mega', '1e400']) {
      expect(() => config({ GRAAL_MCP_MAX_BODY_BYTES: bad }), bad).toThrow(ConfigError);
    }
  });
});

describe('checkHostAndOrigin', () => {
  const loaded = config({ GRAAL_MCP_ALLOWED_ORIGINS: 'https://console.example.com' });

  it('accepts the loopback in all its spellings, port included', () => {
    for (const host of ['127.0.0.1:7332', 'localhost', 'LOCALHOST:1', '[::1]:7332']) {
      expect(checkHostAndOrigin(loaded, { host }), host).toBeUndefined();
    }
  });

  it('refuses a foreign name, an absent or unreadable Host', () => {
    for (const host of ['attacker.example', 'attacker.example:7332', '127.0.0.1.nip.io', '', 'a b']) {
      expect(checkHostAndOrigin(loaded, { host })?.reason, host).toBe('host');
    }
    expect(checkHostAndOrigin(loaded, {})?.reason).toBe('host');
  });

  it('Origin: absent passes (MCP client), declared passes, everything else is refused', () => {
    expect(checkHostAndOrigin(loaded, { host: 'localhost' })).toBeUndefined();
    expect(
      checkHostAndOrigin(loaded, { host: 'localhost', origin: 'https://console.example.com' }),
    ).toBeUndefined();
    for (const origin of [
      'http://console.example.com',
      'https://console.example.com:8443',
      'null',
      'http://localhost',
    ]) {
      expect(checkHostAndOrigin(loaded, { host: 'localhost', origin })?.reason, origin).toBe('origin');
    }
  });
});

describe('SEC-14: destructive tools only open on a non-exposed server', () => {
  it('loopback, no public name: open', () => {
    expect(config({ GRAAL_MCP_ALLOW_DESTRUCTIVE: '1' }).allowDestructive).toBe(true);
    expect(config({ GRAAL_MCP_ALLOW_DESTRUCTIVE: '1', GRAAL_MCP_HOST: '::1' }).allowDestructive).toBe(true);
  });

  it('listening on all interfaces (the deployment): refused at start-up', () => {
    expect(() =>
      config({
        GRAAL_MCP_ALLOW_DESTRUCTIVE: '1',
        GRAAL_MCP_HOST: '0.0.0.0',
        GRAAL_MCP_ALLOWED_HOSTS: 'mcp.example.com',
      }),
    ).toThrow(ConfigError);
  });

  it('an accepted public name, even when listening on the loopback: refused', () => {
    expect(() =>
      config({ GRAAL_MCP_ALLOW_DESTRUCTIVE: '1', GRAAL_MCP_ALLOWED_HOSTS: 'localhost,mcp.example.com' }),
    ).toThrow(/SEC-14/);
  });

  it('without the variable, an exposed server starts, without destructive tools', () => {
    expect(
      config({ GRAAL_MCP_HOST: '0.0.0.0', GRAAL_MCP_ALLOWED_HOSTS: 'mcp.example.com' }).allowDestructive,
    ).toBe(false);
  });
});
