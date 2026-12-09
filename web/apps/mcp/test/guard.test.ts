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
 * La configuration des gardes et leur logique pure, sans réseau. Le comportement HTTP de bout en
 * bout (403, 413, aucun appel à l'API) est dans `http.test.ts`.
 */

const TENANTS = JSON.stringify([{ tenant: 't', realm: 't', clientId: 'c', clientSecret: 's' }]);
const config = (env: Record<string, string> = {}) =>
  loadConfig({ GRAAL_MCP_TENANTS: TENANTS, ...env } as NodeJS.ProcessEnv);

describe('lecture des noms et des origines', () => {
  it('hostnameOf ignore le port et la casse, garde les crochets IPv6', () => {
    expect(hostnameOf('LocalHost:7332')).toBe('localhost');
    expect(hostnameOf('127.0.0.1')).toBe('127.0.0.1');
    expect(hostnameOf('[::1]:7332')).toBe('[::1]');
    expect(hostnameOf('mcp.exemple.fr:443')).toBe('mcp.exemple.fr');
  });

  it('hostnameOf refuse ce qui n’est pas un hôte', () => {
    for (const value of ['', ' ', 'http://x', 'a/b', 'user@host', 'a b', 'x?y']) {
      expect(hostnameOf(value), value).toBeUndefined();
    }
  });

  it('originOf canonise, et refuse null et les schémas non http(s)', () => {
    expect(originOf('https://Console.Exemple.fr:443/chemin')).toBe('https://console.exemple.fr');
    expect(originOf('http://127.0.0.1:5173')).toBe('http://127.0.0.1:5173');
    expect(originOf('null')).toBeUndefined();
    expect(originOf('file:///tmp/x.html')).toBeUndefined();
    expect(originOf('chrome-extension://abc')).toBeUndefined();
  });

  it('défauts : la boucle locale, plus l’adresse d’écoute si elle est précise', () => {
    expect(defaultAllowedHosts('127.0.0.1')).toEqual(['localhost', '127.0.0.1', '[::1]']);
    expect(defaultAllowedHosts('::1')).toEqual(['localhost', '127.0.0.1', '[::1]']);
    expect(defaultAllowedHosts('10.0.0.5')).toEqual(['localhost', '127.0.0.1', '[::1]', '10.0.0.5']);
    expect(defaultAllowedHosts('0.0.0.0')).toEqual(['localhost', '127.0.0.1', '[::1]']);
    expect(defaultAllowedHosts('::')).toEqual(['localhost', '127.0.0.1', '[::1]']);
  });
});

describe('loadConfig : variables des gardes', () => {
  it('sans rien : boucle locale, aucune origine, 1 Mio', () => {
    const loaded = config();
    expect(loaded.allowedHosts).toEqual(['localhost', '127.0.0.1', '[::1]']);
    expect(loaded.allowedHostsDeclared).toBe(false);
    expect(loaded.allowedOrigins).toEqual([]);
    expect(loaded.maxBodyBytes).toBe(DEFAULT_MAX_BODY_BYTES);
    expect(DEFAULT_MAX_BODY_BYTES).toBe(1_048_576);
  });

  it('GRAAL_MCP_ALLOWED_HOSTS remplace les défauts, normalisé et dédoublonné', () => {
    const loaded = config({
      GRAAL_MCP_ALLOWED_HOSTS: 'MCP.exemple.fr:443, mcp.exemple.fr ,graal-mcp.graal.svc',
    });
    expect(loaded.allowedHosts).toEqual(['mcp.exemple.fr', 'graal-mcp.graal.svc']);
    expect(loaded.allowedHostsDeclared).toBe(true);
  });

  it('GRAAL_MCP_ALLOWED_HOSTS=* est refusé : la garde ne se désactive pas', () => {
    expect(() => config({ GRAAL_MCP_ALLOWED_HOSTS: '*' })).toThrow(ConfigError);
    expect(() => config({ GRAAL_MCP_ALLOWED_HOSTS: 'http://mcp.exemple.fr' })).toThrow(/nom d'hôte/);
  });

  it('GRAAL_MCP_ALLOWED_ORIGINS : origines canonisées ; *, null et les chemins sont refusés', () => {
    expect(config({ GRAAL_MCP_ALLOWED_ORIGINS: 'https://Console.exemple.fr/' }).allowedOrigins).toEqual([
      'https://console.exemple.fr',
    ]);
    for (const bad of ['*', 'null', 'console.exemple.fr', 'file:///x']) {
      expect(() => config({ GRAAL_MCP_ALLOWED_ORIGINS: bad }), bad).toThrow(ConfigError);
    }
  });

  it('GRAAL_MCP_MAX_BODY_BYTES : entier strictement positif', () => {
    expect(config({ GRAAL_MCP_MAX_BODY_BYTES: '2048' }).maxBodyBytes).toBe(2048);
    for (const bad of ['0', '-1', '1.5', 'un mega', '1e400']) {
      expect(() => config({ GRAAL_MCP_MAX_BODY_BYTES: bad }), bad).toThrow(ConfigError);
    }
  });
});

describe('checkHostAndOrigin', () => {
  const loaded = config({ GRAAL_MCP_ALLOWED_ORIGINS: 'https://console.exemple.fr' });

  it('admet la boucle locale sous toutes ses écritures, port compris', () => {
    for (const host of ['127.0.0.1:7332', 'localhost', 'LOCALHOST:1', '[::1]:7332']) {
      expect(checkHostAndOrigin(loaded, { host }), host).toBeUndefined();
    }
  });

  it('refuse un nom étranger, un Host absent ou illisible', () => {
    for (const host of ['attaquant.example', 'attaquant.example:7332', '127.0.0.1.nip.io', '', 'a b']) {
      expect(checkHostAndOrigin(loaded, { host })?.reason, host).toBe('host');
    }
    expect(checkHostAndOrigin(loaded, {})?.reason).toBe('host');
  });

  it('Origin : absent passe (client MCP), déclaré passe, tout le reste est refusé', () => {
    expect(checkHostAndOrigin(loaded, { host: 'localhost' })).toBeUndefined();
    expect(
      checkHostAndOrigin(loaded, { host: 'localhost', origin: 'https://console.exemple.fr' }),
    ).toBeUndefined();
    for (const origin of [
      'http://console.exemple.fr',
      'https://console.exemple.fr:8443',
      'null',
      'http://localhost',
    ]) {
      expect(checkHostAndOrigin(loaded, { host: 'localhost', origin })?.reason, origin).toBe('origin');
    }
  });
});

describe('SEC-14 : les outils destructifs ne s’ouvrent que sur un serveur non exposé', () => {
  it('boucle locale, aucun nom public : ouverts', () => {
    expect(config({ GRAAL_MCP_ALLOW_DESTRUCTIVE: '1' }).allowDestructive).toBe(true);
    expect(config({ GRAAL_MCP_ALLOW_DESTRUCTIVE: '1', GRAAL_MCP_HOST: '::1' }).allowDestructive).toBe(true);
  });

  it('écoute sur toutes les interfaces (le déploiement) : refusé au démarrage', () => {
    expect(() =>
      config({
        GRAAL_MCP_ALLOW_DESTRUCTIVE: '1',
        GRAAL_MCP_HOST: '0.0.0.0',
        GRAAL_MCP_ALLOWED_HOSTS: 'mcp.exemple.fr',
      }),
    ).toThrow(ConfigError);
  });

  it('un nom public admis, même en écoutant sur la boucle locale : refusé', () => {
    expect(() =>
      config({ GRAAL_MCP_ALLOW_DESTRUCTIVE: '1', GRAAL_MCP_ALLOWED_HOSTS: 'localhost,mcp.exemple.fr' }),
    ).toThrow(/SEC-14/);
  });

  it('sans la variable, un serveur exposé démarre, sans destructif', () => {
    expect(
      config({ GRAAL_MCP_HOST: '0.0.0.0', GRAAL_MCP_ALLOWED_HOSTS: 'mcp.exemple.fr' }).allowDestructive,
    ).toBe(false);
  });
});
