// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';
import type { LlmTokenUsage } from '../llm/llm-api';

/**
 * Assistant documentaire (RAG, ADR 0080 §4) — tag `rag` de `merged.yaml`. Appels typés locaux, corps
 * en `application/json` (sauf le dépôt d'un fichier, en multipart, pièce `file`).
 *
 * Droits : `/rag/read` sur le projet pour lire, chercher et converser ; `/rag/write` pour ajouter ou
 * retirer un document ; `/rag/admin` pour créer ou supprimer un index. L'ajout et la conversation
 * passent par la passerelle : budget et masquage du projet s'appliquent (429 `llm_quota_exceeded`).
 */
export type RagIndex = {
  id: string;
  project_id: string;
  name: string;
  description?: string;
  embedding_model?: string;
  dimension?: number | null;
  chunk_size?: number;
  chunk_overlap?: number;
  /** `pgvector` ou `portable` (similarité cosinus calculée par graal-api). */
  backend?: string | null;
  document_count?: number;
  chunk_count?: number;
  created?: string;
  updated?: string;
};
export type RagIndexInput = {
  project_id: string;
  name: string;
  description?: string;
  embedding_model?: string;
  chunk_size?: number;
  chunk_overlap?: number;
};
export type RagDocument = {
  id: string;
  index_id: string;
  title: string;
  source?: string;
  mime_type?: string;
  size_bytes?: number;
  chunk_count?: number;
  metadata?: Record<string, unknown>;
  created?: string;
};
export type RagTextInput = { title: string; content: string; source?: string };
export type RagTableInput = { query: string; datawarehouse_id?: string; title?: string; max_rows?: number };
/** Schéma `RagHit` ; `n` = son numéro dans une réponse (`[n]` du texte). */
export type RagHit = {
  n?: number;
  chunk_id?: string;
  document_id?: string;
  title?: string;
  source?: string;
  ordinal?: number;
  content?: string;
  score?: number;
};
export type RagAnswer = {
  answer?: string;
  model?: string;
  sources?: RagHit[];
  cited?: number[];
  usage?: LlmTokenUsage;
};

/** Formats acceptés par `POST …/files` (contrat) et taille maximale (20 Mio). */
export const RAG_FILE_ACCEPT = '.pdf,.txt,.md,.markdown,.csv,.json,.html,.htm';
export const RAG_FILE_MAX_BYTES = 20 * 1024 * 1024;

const enc = encodeURIComponent;
const index = (indexId: string) => `/rag/indexes/${enc(indexId)}`;

export const listRagIndexes = (projectId: string, signal?: AbortSignal) =>
  apiFetch<RagIndex[]>({ url: '/rag/indexes', method: 'GET', params: { project_id: projectId }, signal });
export const getRagIndex = (indexId: string, signal?: AbortSignal) =>
  apiFetch<RagIndex>({ url: index(indexId), method: 'GET', signal });
export const createRagIndex = (input: RagIndexInput) =>
  apiFetch<RagIndex>({ url: '/rag/indexes', method: 'POST', data: input });
export const deleteRagIndex = (indexId: string) => apiFetch<void>({ url: index(indexId), method: 'DELETE' });

export const listRagDocuments = (indexId: string, signal?: AbortSignal) =>
  apiFetch<RagDocument[]>({ url: `${index(indexId)}/documents`, method: 'GET', signal });
export const addRagText = (indexId: string, input: RagTextInput) =>
  apiFetch<RagDocument>({ url: `${index(indexId)}/documents`, method: 'POST', data: input });
/** Multipart, une pièce `file` ; le navigateur pose la frontière (pas de `Content-Type` à la main). */
export const uploadRagFile = (indexId: string, file: File) => {
  const form = new FormData();
  form.append('file', file, file.name);
  return apiFetch<RagDocument>({ url: `${index(indexId)}/files`, method: 'POST', body: form });
};
/** La requête s'exécute SOUS LES DROITS de l'appelant, en lecture seule, une ligne par paragraphe. */
export const indexRagTable = (indexId: string, input: RagTableInput) =>
  apiFetch<RagDocument>({ url: `${index(indexId)}/tables`, method: 'POST', data: input });
export const deleteRagDocument = (indexId: string, documentId: string) =>
  apiFetch<void>({ url: `${index(indexId)}/documents/${enc(documentId)}`, method: 'DELETE' });

export const queryRagIndex = (indexId: string, input: { query: string; top_k?: number }) =>
  apiFetch<RagHit[]>({ url: `${index(indexId)}/query`, method: 'POST', data: input });
export const askRagIndex = (indexId: string, input: { question: string; model?: string; top_k?: number }) =>
  apiFetch<RagAnswer>({ url: `${index(indexId)}/chat`, method: 'POST', data: input });

export const ragKeys = {
  indexes: (tenant: string, projectId: string) => [tenant, 'rag', 'indexes', projectId] as const,
  index: (tenant: string, indexId: string) => [tenant, 'rag', 'index', indexId] as const,
  documents: (tenant: string, indexId: string) => [tenant, 'rag', 'index', indexId, 'documents'] as const,
};

export const ragIndexesQuery = (tenant: string, projectId: string) =>
  queryOptions({
    queryKey: ragKeys.indexes(tenant, projectId),
    queryFn: ({ signal }) => listRagIndexes(projectId, signal),
  });
export const ragIndexQuery = (tenant: string, indexId: string) =>
  queryOptions({
    queryKey: ragKeys.index(tenant, indexId),
    queryFn: ({ signal }) => getRagIndex(indexId, signal),
  });
export const ragDocumentsQuery = (tenant: string, indexId: string) =>
  queryOptions({
    queryKey: ragKeys.documents(tenant, indexId),
    queryFn: ({ signal }) => listRagDocuments(indexId, signal),
  });
