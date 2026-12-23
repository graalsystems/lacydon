// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import type { TFunction } from 'i18next';
import { describe, expect, it } from 'vitest';
import type { ContractDataStore } from './datastore-api';
import {
  accessValues,
  ecphoriaDefaults,
  ecphoriaIssues,
  formatPodLabels,
  parsePodLabels,
  toAccessPayload,
  toEcphoriaOptions,
} from './ecphoria-options';

/** The message keys are enough: the test judges WHICH rule rejects, not its text. */
const t = ((key: string) => key) as unknown as TFunction;
// A dummy fingerprint (64 hex digits): never a secret.
const FINGERPRINT = 'ef'.repeat(32);

const issuesOf = (values: Record<string, unknown>) =>
  ecphoriaIssues(t, { ...ecphoriaDefaults(), ...values }).map((issue) => [issue.path, issue.message]);

describe('Ecphoria options: input by fingerprint, same rules as the server', () => {
  it('pod labels: comma-separated key=value, otherwise refused', () => {
    expect(parsePodLabels('app=assistant, tier=web')).toEqual({ app: 'assistant', tier: 'web' });
    expect(parsePodLabels('')).toEqual({});
    expect(parsePodLabels('no-equals')).toBeUndefined();
    expect(parsePodLabels('a=b,a=c')).toBeUndefined();
    expect(parsePodLabels('-bad=x')).toBeUndefined();
    expect(formatPodLabels({ app: 'a', tier: 'b' })).toBe('app=a,tier=b');
  });

  it('by default: no provider, default profile, no key: nothing to refuse', () => {
    expect(issuesOf({})).toEqual([]);
    expect(toEcphoriaOptions(ecphoriaDefaults())).toEqual({
      engine: 'ecphoria',
      embedding: { provider: 'none' },
      lexical_profile: 'default',
    });
  });

  it('a key: name, role and 64-hex fingerprint — never the secret', () => {
    const key = { name: 'assistant', role: 'reader', sha256: FINGERPRINT };
    expect(issuesOf({ ecClientKeys: [key] })).toEqual([]);
    expect(issuesOf({ ecClientKeys: [{ ...key, sha256: 'the-cleartext-secret' }] })).toEqual([
      ['ecClientKeys', 'datastores.ecphoria.errors.fingerprint'],
    ]);
    expect(issuesOf({ ecClientKeys: [{ ...key, sha256: FINGERPRINT.toUpperCase() }] })).toHaveLength(1);
    expect(issuesOf({ ecClientKeys: [{ ...key, name: 'Bad Nom' }] })[0]?.[1]).toBe(
      'datastores.ecphoria.errors.keyName',
    );
    expect(issuesOf({ ecClientKeys: [{ ...key, role: 'root' }] })[0]?.[1]).toBe(
      'datastores.ecphoria.errors.keyRole',
    );
    expect(issuesOf({ ecClientKeys: [key, { ...key, sha256: 'ab'.repeat(32) }] })[0]?.[1]).toBe(
      'datastores.ecphoria.errors.keyDuplicate',
    );
    // a completely empty row (added then left) is neither rejected nor sent
    expect(issuesOf({ ecClientKeys: [{ name: '', role: '', sha256: '' }] })).toEqual([]);
  });

  it('an external client: DNS namespace and labels MANDATORY (an empty selector would open everything)', () => {
    expect(issuesOf({ ecExternalClients: [{ namespace: 'assistant', labels: 'app=docs' }] })).toEqual([]);
    expect(issuesOf({ ecExternalClients: [{ namespace: 'assistant', labels: '' }] })[0]?.[1]).toBe(
      'datastores.ecphoria.errors.podLabels',
    );
    expect(issuesOf({ ecExternalClients: [{ namespace: 'Assistant_', labels: 'a=b' }] })[0]?.[1]).toBe(
      'datastores.ecphoria.errors.namespace',
    );
  });

  it('the vector provider: address required for ollama, bounded dimension', () => {
    expect(issuesOf({ ecEmbeddingProvider: 'ollama' })[0]?.[1]).toBe(
      'datastores.ecphoria.errors.providerUrlRequired',
    );
    expect(
      issuesOf({
        ecEmbeddingProvider: 'ollama',
        ecEmbeddingUrl: 'http://ollama.ia.svc:11434',
        ecEmbeddingDimension: '9000',
      })[0],
    ).toEqual(['ecEmbeddingDimension', 'datastores.ecphoria.errors.dimension']);
    expect(
      toEcphoriaOptions({
        ...ecphoriaDefaults(),
        ecEmbeddingProvider: 'ollama',
        ecEmbeddingModel: 'nomic-embed-text',
        ecEmbeddingDimension: '768',
        ecEmbeddingUrl: 'http://ollama.ia.svc:11434',
        ecLexicalProfile: 'multilingual',
        ecClientKeys: [{ name: 'assistant', role: 'reader', sha256: FINGERPRINT }],
        ecExternalClients: [{ namespace: 'assistant', labels: 'app=docs' }],
      }),
    ).toEqual({
      engine: 'ecphoria',
      embedding: {
        provider: 'ollama',
        model: 'nomic-embed-text',
        dimension: 768,
        url: 'http://ollama.ia.svc:11434',
      },
      lexical_profile: 'multilingual',
      client_keys: [{ name: 'assistant', role: 'reader', sha256: FINGERPRINT }],
      external_clients: [{ namespace: 'assistant', pod_labels: { app: 'docs' } }],
    });
  });

  it('edit keys and clients: the JSON Patch touches only /options/client_keys and /options/external_clients', () => {
    const store: ContractDataStore = {
      id: 'ds_ecphoria_corpus',
      name: 'corpus-memory',
      engine: 'ecphoria',
      options: {
        engine: 'ecphoria',
        embedding: { provider: 'none' },
        lexical_profile: 'default',
        client_keys: [{ name: 'assistant', role: 'reader', sha256: FINGERPRINT }],
      },
    };
    // unchanged: no operation (an identical PATCH restarts nothing on the server side)
    expect(toJsonPatch(store, toAccessPayload(store, accessValues(store)))).toEqual([]);
    const values = {
      ...accessValues(store),
      ecClientKeys: [
        ...(accessValues(store)['ecClientKeys'] as unknown[]),
        { name: 'ingestion', role: 'writer', sha256: 'ab'.repeat(32) },
      ],
      ecExternalClients: [{ namespace: 'ingestion', labels: 'job=corpus' }],
    };
    const patch = toJsonPatch(store, toAccessPayload(store, values));
    expect(patch.map((operation) => operation.path).sort()).toEqual([
      '/options/client_keys',
      '/options/external_clients',
    ]);
    // emptying a list removes it, without emitting `[]`
    const emptied = toAccessPayload(store, { ...accessValues(store), ecClientKeys: [] });
    expect(toJsonPatch(store, emptied)).toEqual([{ op: 'remove', path: '/options/client_keys' }]);
  });
});
