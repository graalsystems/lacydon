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

/** Les clés de message suffisent : le test juge QUELLE règle refuse, pas son texte. */
const t = ((key: string) => key) as unknown as TFunction;
// Une empreinte factice (64 hexadécimaux) : jamais un secret.
const FINGERPRINT = 'ef'.repeat(32);

const issuesOf = (values: Record<string, unknown>) =>
  ecphoriaIssues(t, { ...ecphoriaDefaults(), ...values }).map((issue) => [issue.path, issue.message]);

describe('options Ecphoria : saisie par empreinte, mêmes règles que le serveur', () => {
  it('les étiquettes de pods : clé=valeur séparées par des virgules, sinon refusées', () => {
    expect(parsePodLabels('app=assistant, tier=web')).toEqual({ app: 'assistant', tier: 'web' });
    expect(parsePodLabels('')).toEqual({});
    expect(parsePodLabels('sans-egal')).toBeUndefined();
    expect(parsePodLabels('a=b,a=c')).toBeUndefined();
    expect(parsePodLabels('-mauvais=x')).toBeUndefined();
    expect(formatPodLabels({ app: 'a', tier: 'b' })).toBe('app=a,tier=b');
  });

  it('par défaut : aucun fournisseur, profil par défaut, aucune clé : rien à refuser', () => {
    expect(issuesOf({})).toEqual([]);
    expect(toEcphoriaOptions(ecphoriaDefaults())).toEqual({
      engine: 'ecphoria',
      embedding: { provider: 'none' },
      lexical_profile: 'default',
    });
  });

  it('une clé : nom, rôle et empreinte de 64 hexadécimaux — jamais le secret', () => {
    const key = { name: 'assistant', role: 'reader', sha256: FINGERPRINT };
    expect(issuesOf({ ecClientKeys: [key] })).toEqual([]);
    expect(issuesOf({ ecClientKeys: [{ ...key, sha256: 'le-secret-en-clair' }] })).toEqual([
      ['ecClientKeys', 'datastores.ecphoria.errors.fingerprint'],
    ]);
    expect(issuesOf({ ecClientKeys: [{ ...key, sha256: FINGERPRINT.toUpperCase() }] })).toHaveLength(1);
    expect(issuesOf({ ecClientKeys: [{ ...key, name: 'Mauvais Nom' }] })[0]?.[1]).toBe(
      'datastores.ecphoria.errors.keyName',
    );
    expect(issuesOf({ ecClientKeys: [{ ...key, role: 'root' }] })[0]?.[1]).toBe(
      'datastores.ecphoria.errors.keyRole',
    );
    expect(issuesOf({ ecClientKeys: [key, { ...key, sha256: 'ab'.repeat(32) }] })[0]?.[1]).toBe(
      'datastores.ecphoria.errors.keyDuplicate',
    );
    // une ligne entièrement vide (ajoutée puis laissée) n'est ni refusée ni envoyée
    expect(issuesOf({ ecClientKeys: [{ name: '', role: '', sha256: '' }] })).toEqual([]);
  });

  it('un client externe : espace de noms DNS et étiquettes OBLIGATOIRES (un sélecteur vide ouvrirait tout)', () => {
    expect(issuesOf({ ecExternalClients: [{ namespace: 'assistant', labels: 'app=docs' }] })).toEqual([]);
    expect(issuesOf({ ecExternalClients: [{ namespace: 'assistant', labels: '' }] })[0]?.[1]).toBe(
      'datastores.ecphoria.errors.podLabels',
    );
    expect(issuesOf({ ecExternalClients: [{ namespace: 'Assistant_', labels: 'a=b' }] })[0]?.[1]).toBe(
      'datastores.ecphoria.errors.namespace',
    );
  });

  it('le fournisseur de vecteurs : adresse exigée pour ollama, dimension bornée', () => {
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

  it('éditer clés et clients : le JSON Patch ne touche que /options/client_keys et /options/external_clients', () => {
    const store: ContractDataStore = {
      id: 'ds_ecphoria_corpus',
      name: 'memoire-corpus',
      engine: 'ecphoria',
      options: {
        engine: 'ecphoria',
        embedding: { provider: 'none' },
        lexical_profile: 'default',
        client_keys: [{ name: 'assistant', role: 'reader', sha256: FINGERPRINT }],
      },
    };
    // inchangé : aucun opération (un PATCH identique ne redémarre rien côté serveur)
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
    // vider une liste la retire, sans émettre `[]`
    const emptied = toAccessPayload(store, { ...accessValues(store), ecClientKeys: [] });
    expect(toJsonPatch(store, emptied)).toEqual([{ op: 'remove', path: '/options/client_keys' }]);
  });
});
